// SPDX-License-Identifier: GPL-3.0-only
// BLE KISS interface adapted from sh123/esp32_loraprs.
#include <Arduino.h>
#include <NimBLEDevice.h>
#include <Preferences.h>
#include <RadioLib.h>
#include <SPI.h>
#include <driver/gpio.h>
#include <esp_sleep.h>

#include <atomic>
#include <cerrno>
#include <cstdlib>
#include <cstring>

#include "kiss.h"

namespace {

constexpr int PinNss = 1;
constexpr int PinSck = 3;
constexpr int PinMosi = 4;
constexpr int PinMiso = 7;
constexpr int PinDio0 = 6;
constexpr int PinReset = 10;
constexpr int PinLed = 8; // ESP32-C3 SuperMini blue status LED, active-low.

constexpr uint32_t Bw125Hz = 125000;
constexpr uint32_t Bw250Hz = 250000;
constexpr uint32_t Bw500Hz = 500000;
constexpr uint8_t CodingRate = 5;
constexpr uint8_t SyncWord = 0x12;
constexpr uint8_t Preamble = 8;
constexpr uint8_t ProfileVersion = 2;
constexpr uint8_t FlagTxEnabled = 0x01;
constexpr uint8_t FlagBw250 = 0x02;
constexpr uint8_t FlagBw500 = 0x04;
constexpr uint8_t FlagBwMask = FlagBw250 | FlagBw500;

struct Profile {
  uint32_t frequencyHz = 433920000;
  int8_t powerDbm = 17;
  uint8_t spreadingFactor = 7;
  uint8_t flags = 0;
  uint8_t version = ProfileVersion;
};
static_assert(sizeof(Profile) == 8, "NVS profile layout changed");

bool isTxEnabled(const Profile& p) {
  return (p.flags & FlagTxEnabled) != 0;
}

uint8_t bwFlagsOf(uint32_t bwHz) {
  if (bwHz == Bw500Hz) return FlagBw500;
  if (bwHz == Bw250Hz) return FlagBw250;
  return 0;
}

uint32_t bandwidthHzOf(const Profile& p) {
  if (p.flags & FlagBw500) return Bw500Hz;
  if (p.flags & FlagBw250) return Bw250Hz;
  return Bw125Hz;
}

constexpr char ServiceUuid[] = "00000001-ba2a-46c9-ae49-01b0961f68bb";
constexpr char WriteUuid[] = "00000002-ba2a-46c9-ae49-01b0961f68bb";
constexpr char NotifyUuid[] = "00000003-ba2a-46c9-ae49-01b0961f68bb";
constexpr uint16_t AttMtu = 185;
constexpr uint16_t DefaultAttMtu = 23;
constexpr size_t BleQueueDepth = 16;
constexpr uint32_t MaxChunkAgeMs = 300;
constexpr uint32_t BleIdleSleepMs = 60000;
constexpr uint32_t ActiveLoopHoldMs = 2000;
constexpr uint16_t NoConnection = BLE_HS_CONN_HANDLE_NONE;

struct BleChunk {
  uint32_t session;
  uint32_t stream;
  uint32_t receivedAt;
  uint16_t size;
  uint8_t data[AttMtu - 3];
};

enum class RadioState { Offline, Receive, Transmit };

Module radioModule(PinNss, PinDio0, PinReset, RADIOLIB_NC, SPI,
                   SPISettings(2000000, MSBFIRST, SPI_MODE0));
SX1278 radio(&radioModule);
Preferences preferences;
Profile profile;
Profile pendingProfile;
bool hasPendingProfile = false;
bool storageReady = false;
RadioState radioState = RadioState::Offline;
uint32_t lastRadioAttempt = 0;
uint32_t txStartedAt = 0;
uint32_t txTimeoutMs = 0;
uint32_t txAirtimeUs = 0;
size_t txSize = 0;
uint32_t lastActivityAt = 0;
uint32_t lastTrafficAt = 0;

QueueHandle_t bleInput = nullptr;
NimBLEServer* bleServer = nullptr;
NimBLECharacteristic* bleNotify = nullptr;
char bleName[20]{};
bool bleStarted = false;
// The high 16 bits distinguish connections even if the controller reuses a handle.
std::atomic<uint32_t> bleSession{NoConnection};
std::atomic<uint32_t> notifySession{NoConnection};
std::atomic<uint32_t> streamGeneration{0};
std::atomic<uint32_t> missingChunks{0};
uint32_t observedSession = NoConnection;
uint32_t observedStream = 0;
kiss::Parser kissParser;

struct {
  uint32_t tx = 0;
  uint32_t txErrors = 0;
  uint32_t txDisabled = 0;
  uint32_t rx = 0;
  uint32_t rxErrors = 0;
  uint32_t bleDrops = 0;
  uint32_t oldChunks = 0;
} stats;

void status();

uint16_t handleOf(uint32_t session) {
  return static_cast<uint16_t>(session);
}

void changeSession(uint16_t handle) {
  const uint32_t previous = bleSession.load();
  notifySession.store(NoConnection);
  bleSession.store(((previous & 0xffff0000U) + 0x10000U) | handle);
}

class ServerCallbacks : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer* server, NimBLEConnInfo& peer) override {
    if (handleOf(bleSession.load()) != NoConnection) {
      server->disconnect(peer.getConnHandle());
      return;
    }
    changeSession(peer.getConnHandle());
  }

  void onDisconnect(NimBLEServer*, NimBLEConnInfo& peer, int) override {
    if (handleOf(bleSession.load()) == peer.getConnHandle()) {
      changeSession(NoConnection);
    }
  }
};

class CharacteristicCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* characteristic, NimBLEConnInfo& peer) override {
    const uint32_t session = bleSession.load();
    if (handleOf(session) != peer.getConnHandle()) {
      return;
    }
    const NimBLEAttValue value = characteristic->getValue();
    if (value.size() == 0) {
      return;
    }
    BleChunk chunk{};
    if (value.size() <= sizeof(chunk.data)) {
      chunk.session = session;
      chunk.stream = streamGeneration.load();
      chunk.receivedAt = millis();
      chunk.size = value.size();
      memcpy(chunk.data, value.data(), chunk.size);
      if (xQueueSend(bleInput, &chunk, 0) == pdPASS) {
        return;
      }
    }
    // A missing BLE fragment invalidates any unfinished KISS frame.
    streamGeneration.fetch_add(1);
    missingChunks.fetch_add(1);
  }

  void onSubscribe(NimBLECharacteristic*, NimBLEConnInfo& peer, uint16_t value) override {
    const uint32_t session = bleSession.load();
    if (handleOf(session) == peer.getConnHandle()) {
      notifySession.store((value & 1) ? session : NoConnection);
    }
  }
};

ServerCallbacks serverCallbacks;
CharacteristicCallbacks characteristicCallbacks;

bool startBle() {
  const auto id = static_cast<unsigned long>(ESP.getEfuseMac() >> 24) & 0xffffffUL;
  snprintf(bleName, sizeof(bleName), "LoRaCar-%06lX", id);
  bleInput = xQueueCreate(BleQueueDepth, sizeof(BleChunk));
  if (!bleInput || !NimBLEDevice::init(bleName)) {
    return false;
  }
  NimBLEDevice::setMTU(AttMtu);
  bleServer = NimBLEDevice::createServer();
  if (!bleServer) {
    return false;
  }
  bleServer->setCallbacks(&serverCallbacks, false);
  bleServer->advertiseOnDisconnect(true);
  auto* service = bleServer->createService(ServiceUuid);
  if (!service) {
    return false;
  }
  auto* input = service->createCharacteristic(WriteUuid,
      NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR, AttMtu - 3);
  bleNotify = service->createCharacteristic(NotifyUuid, NIMBLE_PROPERTY::NOTIFY, AttMtu - 3);
  if (!input || !bleNotify) {
    return false;
  }
  input->setCallbacks(&characteristicCallbacks);
  bleNotify->setCallbacks(&characteristicCallbacks);
  if (!service->start()) {
    return false;
  }

  auto* advertising = NimBLEDevice::getAdvertising();
  NimBLEAdvertisementData scanResponse;
  scanResponse.setName(bleName);
  advertising->enableScanResponse(true);
  advertising->setMinInterval(240);
  advertising->setMaxInterval(400);
  return advertising->addServiceUUID(ServiceUuid) &&
         advertising->setScanResponseData(scanResponse) && advertising->start();
}

bool notifyFrame(uint32_t session, uint8_t command, const uint8_t* data, size_t size) {
  if (!bleNotify || handleOf(session) == NoConnection || notifySession.load() != session) {
    return false;
  }
  uint8_t encoded[kiss::MaxEncoded];
  const size_t length = kiss::encode(command, data, size, encoded);
  const uint16_t peerMtu = bleServer->getPeerMTU(handleOf(session));
  const size_t blockSize = (peerMtu >= DefaultAttMtu && peerMtu <= AttMtu
                           ? peerMtu : DefaultAttMtu) - 3;
  for (size_t offset = 0; offset < length; offset += blockSize) {
    const size_t bytes = min(blockSize, length - offset);
    if (bleSession.load() != session || notifySession.load() != session ||
        !bleNotify->notify(encoded + offset, bytes, handleOf(session))) {
      return false;
    }
  }
  return length != 0;
}

bool validProfile(const Profile& candidate) {
  return candidate.version == ProfileVersion &&
         (candidate.flags & ~(FlagTxEnabled | FlagBwMask)) == 0 &&
         (candidate.flags & FlagBwMask) != FlagBwMask &&
         candidate.frequencyHz >= 430000000 && candidate.frequencyHz <= 440000000 &&
         candidate.powerDbm >= 2 && candidate.powerDbm <= 17 &&
         (candidate.spreadingFactor == 7 || candidate.spreadingFactor == 8);
}

void loadProfile() {
  storageReady = preferences.begin("lora-car");
  if (!storageReady) {
    Serial.println("NVS OPEN ERROR");
    return;
  }
  if (preferences.getBytesLength("profile") == sizeof(Profile)) {
    Profile stored;
    if (preferences.getBytes("profile", &stored, sizeof(stored)) == sizeof(stored)) {
      if (stored.version == 1 && stored.flags <= 1) {
        stored.flags = stored.flags ? FlagTxEnabled : 0;
        stored.version = ProfileVersion;
      }
      if (validProfile(stored)) {
        profile = stored;
        return;
      }
    }
    Serial.println("NVS INVALID PROFILE; defaults loaded");
  }
}

bool saveProfile(const Profile& candidate) {
  if (!storageReady) {
    Serial.println("NVS SAVE ERROR; check STATUS before and after reboot");
    return false;
  }
  Profile stored;
  if (preferences.getBytesLength("profile") == sizeof(Profile) &&
      preferences.getBytes("profile", &stored, sizeof(stored)) == sizeof(stored) &&
      memcmp(&stored, &candidate, sizeof(Profile)) == 0) {
    return true;
  }
  if (preferences.putBytes("profile", &candidate, sizeof(candidate)) == sizeof(candidate)) {
    return true;
  }
  Serial.println("NVS SAVE ERROR; check STATUS before and after reboot");
  return false;
}

bool startReceive() {
  const int16_t result = radio.startReceive();
  if (result != RADIOLIB_ERR_NONE) {
    Serial.printf("RADIO RX START ERROR %d\n", result);
    radioState = RadioState::Offline;
    lastRadioAttempt = millis();
    return false;
  }
  radioState = RadioState::Receive;
  return true;
}

bool configureRadio(const Profile& settings) {
  radioState = RadioState::Offline;
  lastRadioAttempt = millis();
  const uint32_t bwHz = bandwidthHzOf(settings);
  int16_t result = radio.begin(settings.frequencyHz / 1000000.0f, bwHz / 1000.0f,
                               settings.spreadingFactor, CodingRate, SyncWord,
                               settings.powerDbm, Preamble);
  if (result == RADIOLIB_ERR_NONE) {
    result = radio.setCRC(true);
  }
  if (result != RADIOLIB_ERR_NONE) {
    Serial.printf("RADIO SX1278 INIT ERROR %d (check 3V3, SPI, reset and module)\n", result);
    return false;
  }
  if (!startReceive()) {
    return false;
  }
  Serial.printf("RADIO SX1278 RX READY %lu Hz SF%u BW%lu power=%d dBm\n",
                static_cast<unsigned long>(settings.frequencyHz),
                settings.spreadingFactor, static_cast<unsigned long>(bwHz / 1000),
                settings.powerDbm);
  return true;
}

uint32_t loraAirtimeUs(size_t bytes, uint8_t spreadingFactor, uint32_t bwHz) {
  // The supported profiles use an explicit header, CRC and SF7 or SF8 at
  // 125 or 250 kHz, so the low-data-rate optimization term is zero.
  const uint32_t numerator = 8 * bytes - 4 * spreadingFactor + 44;
  const uint32_t denominator = 4 * spreadingFactor;
  const uint32_t payloadSymbols = 8 + ((numerator + denominator - 1) / denominator) * CodingRate;
  const uint32_t quarterSymbols = 4 * (Preamble + payloadSymbols) + 17;
  return static_cast<uint64_t>(quarterSymbols) * (1UL << spreadingFactor) * 250000 / bwHz;
}

void startTransmit(const uint8_t* data, size_t size) {
  if (!isTxEnabled(profile) || radioState != RadioState::Receive) {
    ++stats.txDisabled;
    return;
  }
  // Derive the timeout from the configured profile. RadioLib's register
  // reads can return an error as an unsigned airtime when SPI is unstable.
  txAirtimeUs = loraAirtimeUs(size, profile.spreadingFactor, bandwidthHzOf(profile));
  txTimeoutMs = txAirtimeUs / 500 + 20;
  const int16_t result = radio.startTransmit(data, size);
  if (result != RADIOLIB_ERR_NONE) {
    ++stats.txErrors;
    Serial.printf("RADIO TX START ERROR %d\n", result);
    configureRadio(profile);
    return;
  }
  txStartedAt = millis();
  lastTrafficAt = txStartedAt;
  txSize = size;
  radioState = RadioState::Transmit;
}

void serviceRadio() {
  if (radioState == RadioState::Offline) {
    if (millis() - lastRadioAttempt >= 3000) {
      configureRadio(profile);
    }
    return;
  }

  // Poll the SX1278 interrupt register so RX and TX do not depend on DIO0.
  const uint32_t irq = radio.getIrqFlags();
  if (radioState == RadioState::Transmit) {
    const bool done = (irq & RADIOLIB_SX127X_CLEAR_IRQ_FLAG_TX_DONE) != 0;
    if (!done && millis() - txStartedAt < txTimeoutMs) {
      return;
    }
    const int16_t result = radio.finishTransmit();
    if (done && result == RADIOLIB_ERR_NONE) {
      ++stats.tx;
      Serial.printf("TX #%lu bytes=%u airtime_us=%lu\n", static_cast<unsigned long>(stats.tx),
                    static_cast<unsigned>(txSize), static_cast<unsigned long>(txAirtimeUs));
      if (hasPendingProfile) {
        hasPendingProfile = false;
        if (configureRadio(pendingProfile)) {
          profile = pendingProfile;
          status();
        } else {
          configureRadio(profile);
        }
      } else {
        startReceive();
      }
    } else {
      ++stats.txErrors;
      hasPendingProfile = false;
      Serial.printf("RADIO TX ERROR timeout=%d result=%d\n", !done, result);
      configureRadio(profile);
    }
    return;
  }

  if ((irq & RADIOLIB_SX127X_CLEAR_IRQ_FLAG_RX_DONE) == 0) {
    return;
  }
  uint8_t data[kiss::MaxPayload];
  const size_t size = radio.getPacketLength();
  const int16_t result = radio.readData(data, sizeof(data));
  if (result != RADIOLIB_ERR_NONE || size == 0 || size > sizeof(data)) {
    ++stats.rxErrors;
    Serial.printf("RADIO RX ERROR %d size=%u\n", result, static_cast<unsigned>(size));
    return;
  }
  ++stats.rx;
  lastTrafficAt = millis();
  const float rssi = radio.getRSSI();
  const float snr = radio.getSNR();
  const uint32_t session = bleSession.load();
  if (CFG_KISS_EXTENSIONS) {
    uint8_t report[4];
    kiss::writeI16(report, lroundf(rssi));
    kiss::writeI16(report + 2, lroundf(snr * 100));
    notifyFrame(session, kiss::SignalReport, report, sizeof(report));
  }
  if (!notifyFrame(session, kiss::Data, data, size)) {
    ++stats.bleDrops;
  }
  Serial.printf("RX #%lu bytes=%u RSSI=%.0f dBm SNR=%.2f dB\n",
                static_cast<unsigned long>(stats.rx), static_cast<unsigned>(size), rssi, snr);
}

bool applyKissProfile(const uint8_t* data, size_t size) {
  if (size != 34) {
    Serial.println("KISS radio profile rejected: wrong size");
    return false;
  }
  const uint32_t frequencyRx = kiss::readU32(data);
  const uint32_t frequencyTx = kiss::readU32(data + 4);
  const uint8_t modulation = data[8];
  const uint16_t power = kiss::readU16(data + 9);
  const uint32_t bandwidth = kiss::readU32(data + 11);
  const uint16_t spreadingFactor = kiss::readU16(data + 15);
  const uint16_t codingRate = kiss::readU16(data + 17);
  const uint16_t syncWord = kiss::readU16(data + 19);
  const uint8_t crc = data[21];

  if (frequencyRx != frequencyTx || modulation != 0 ||
      (bandwidth != Bw125Hz && bandwidth != Bw250Hz && bandwidth != Bw500Hz) ||
      codingRate != CodingRate || syncWord != SyncWord || crc != 1) {
    Serial.println("KISS radio profile rejected: unsupported modulation parameters");
    return false;
  }
  if (frequencyRx < 430000000 || frequencyRx > 440000000 ||
      power < 2 || power > 17 ||
      (spreadingFactor != 7 && spreadingFactor != 8)) {
    Serial.println("KISS radio profile rejected: frequency/power/SF out of range");
    return false;
  }

  Profile candidate = profile;
  candidate.frequencyHz = frequencyRx;
  candidate.powerDbm = static_cast<int8_t>(power);
  candidate.spreadingFactor = static_cast<uint8_t>(spreadingFactor);
  // The app controls the radio only while it is connected. Opening the LoRa Car
  // link from the phone is the user action that authorizes RF transmission.
  candidate.flags = FlagTxEnabled | bwFlagsOf(bandwidth);
  if (!validProfile(candidate)) {
    Serial.println("KISS radio profile rejected: invalid profile");
    return false;
  }

  if (radioState == RadioState::Transmit) {
    pendingProfile = candidate;
    hasPendingProfile = true;
    Serial.println("KISS radio profile queued after TX");
    return true;
  }

  const bool sameRadio = candidate.frequencyHz == profile.frequencyHz &&
      candidate.powerDbm == profile.powerDbm &&
      candidate.spreadingFactor == profile.spreadingFactor &&
      bandwidthHzOf(candidate) == bandwidthHzOf(profile);
  const bool persist = !isTxEnabled(profile) ||
      candidate.frequencyHz != profile.frequencyHz ||
      candidate.powerDbm != profile.powerDbm ||
      candidate.spreadingFactor != profile.spreadingFactor;
  if (!sameRadio && !configureRadio(candidate)) {
    Serial.println("KISS radio profile apply failed; previous profile restored");
    configureRadio(profile);
    return false;
  }
  if (persist && !saveProfile(candidate)) {
    Serial.println("KISS radio profile save failed; previous profile restored");
    if (!sameRadio) configureRadio(profile);
    return false;
  }

  profile = candidate;
  Serial.println(sameRadio ? "KISS radio parameters match; TX enabled"
                           : "KISS radio profile applied; TX enabled");
  status();
  return true;
}

void handleKiss(const kiss::Frame& frame) {
  if (frame.command == kiss::Data && frame.size > 0) {
    startTransmit(frame.data, frame.size);
  } else if (CFG_KISS_EXTENSIONS && frame.command == kiss::SetHardware) {
    applyKissProfile(frame.data, frame.size);
  }
}

void serviceBle() {
  static BleChunk chunk{};
  static uint16_t nextByte = 0;
  if (!bleStarted) {
    return;
  }
  const uint32_t session = bleSession.load();
  const uint32_t stream = streamGeneration.load();
  if (observedSession != session || observedStream != stream) {
    kissParser.reset();
    nextByte = chunk.size;
    if (observedSession != session) {
      Serial.println(handleOf(session) == NoConnection ? "BLE disconnected" : "BLE connected");
    }
    observedSession = session;
    observedStream = stream;
  }
  for (size_t read = 0; read < BleQueueDepth && radioState != RadioState::Transmit; ++read) {
    if (nextByte == chunk.size) {
      if (xQueueReceive(bleInput, &chunk, 0) != pdPASS) {
        break;
      }
      nextByte = 0;
    }
    if (chunk.session != session || chunk.stream != stream ||
        millis() - chunk.receivedAt > MaxChunkAgeMs) {
      kissParser.reset();
      nextByte = chunk.size;
      ++stats.oldChunks;
      continue;
    }
    while (nextByte < chunk.size && radioState != RadioState::Transmit) {
      if (bleSession.load() != session || streamGeneration.load() != stream) {
        kissParser.reset();
        nextByte = chunk.size;
        return;
      }
      kiss::Frame frame;
      if (kissParser.push(chunk.data[nextByte++], frame)) {
        handleKiss(frame);
      }
    }
  }
}

void clearInput() {
  streamGeneration.fetch_add(1);
  if (bleInput) {
    xQueueReset(bleInput);
  }
}

void status() {
  Serial.printf("BLE %s advertising=%s connected=%s\n", bleName,
                bleStarted && handleOf(bleSession.load()) == NoConnection ? "yes" : "no",
                handleOf(bleSession.load()) == NoConnection ? "no" : "yes");
  Serial.printf("PROFILE %lu Hz %d dBm SF%u BW%lu CR4/5 sync=0x12 CRC=on TX=%s radio=%s\n",
                static_cast<unsigned long>(profile.frequencyHz), profile.powerDbm,
                profile.spreadingFactor, static_cast<unsigned long>(bandwidthHzOf(profile) / 1000),
                isTxEnabled(profile) ? "enabled" : "disabled",
                radioState == RadioState::Receive ? "RX" :
                    radioState == RadioState::Transmit ? "TX" : "offline");
  Serial.printf("COUNTERS tx=%lu tx_error=%lu tx_skipped=%lu rx=%lu rx_error=%lu "
                "ble_drop=%lu ble_old=%lu ble_overflow=%lu\n",
                static_cast<unsigned long>(stats.tx), static_cast<unsigned long>(stats.txErrors),
                static_cast<unsigned long>(stats.txDisabled), static_cast<unsigned long>(stats.rx),
                static_cast<unsigned long>(stats.rxErrors), static_cast<unsigned long>(stats.bleDrops),
                static_cast<unsigned long>(stats.oldChunks),
                static_cast<unsigned long>(missingChunks.load()));
}

bool readNumber(char* token, long& number) {
  if (!token) {
    return false;
  }
  char* tail;
  errno = 0;
  number = strtol(token, &tail, 10);
  return errno == 0 && tail != token && *tail == '\0';
}

void printHelp() {
  Serial.println("STATUS | PROFILE <freq_hz> <power_dbm> <7|8> [125|250|500] | TX ENABLE | TX DISABLE");
}

void runCommand(char* line) {
  lastActivityAt = millis();
  lastTrafficAt = lastActivityAt;
  char* context;
  const char* command = strtok_r(line, " \t", &context);
  if (!command) {
    return;
  }
  if (strcmp(command, "STATUS") == 0) {
    status();
    return;
  }
  Profile candidate = profile;
  if (strcmp(command, "TX") == 0) {
    const char* action = strtok_r(nullptr, " \t", &context);
    if (!action || strtok_r(nullptr, " \t", &context)) {
      printHelp();
      return;
    }
    if (strcmp(action, "DISABLE") == 0) {
      profile.flags &= ~FlagTxEnabled;
      hasPendingProfile = false;
      if (radioState == RadioState::Transmit) {
        radio.finishTransmit();
        startReceive();
      }
      saveProfile(profile);
      clearInput();
      status();
    } else if (strcmp(action, "ENABLE") == 0 && radioState == RadioState::Receive) {
      candidate.flags |= FlagTxEnabled;
      if (saveProfile(candidate)) {
        clearInput();
        profile = candidate;
        status();
      }
    } else {
      Serial.println("TX ENABLE requires radio in RX; see STATUS");
    }
    return;
  }

  if (strcmp(command, "PROFILE") != 0) {
    printHelp();
    return;
  }
  long frequency, power, spreadingFactor;
  long bwKhz = 125;
  if (!readNumber(strtok_r(nullptr, " \t", &context), frequency) ||
      !readNumber(strtok_r(nullptr, " \t", &context), power) ||
      !readNumber(strtok_r(nullptr, " \t", &context), spreadingFactor)) {
    Serial.println("PROFILE expects 430000000..440000000 Hz, 2..17 dBm, SF 7|8 and optional BW 125|250|500");
    return;
  }
  char* bwToken = strtok_r(nullptr, " \t", &context);
  if (bwToken && !readNumber(bwToken, bwKhz)) {
    Serial.println("PROFILE expects BW 125, 250 or 500");
    return;
  }
  if (strtok_r(nullptr, " \t", &context) || frequency < 430000000 || frequency > 440000000 ||
      power < 2 || power > 17 || (spreadingFactor != 7 && spreadingFactor != 8) ||
      (bwKhz != 125 && bwKhz != 250 && bwKhz != 500)) {
    Serial.println("PROFILE expects 430000000..440000000 Hz, 2..17 dBm, SF 7|8 and BW 125|250|500");
    return;
  }
  if (radioState == RadioState::Transmit) {
    Serial.println("RADIO BUSY; release PTT before changing profile");
    return;
  }
  candidate.frequencyHz = frequency;
  candidate.powerDbm = power;
  candidate.spreadingFactor = spreadingFactor;
  candidate.flags = bwFlagsOf(static_cast<uint32_t>(bwKhz) * 1000U);
  if (configureRadio(candidate) && saveProfile(candidate)) {
    profile = candidate;
    clearInput();
    status();
  } else {
    configureRadio(profile);
  }
}

void serviceUsb() {
  static char line[64];
  static size_t size = 0;
  static bool tooLong = false;
  for (size_t read = 0; read < sizeof(line) && Serial.available(); ++read) {
    const int value = Serial.read();
    if (value == '\r' || value == '\n') {
      if (tooLong) {
        printHelp();
      } else if (size) {
        line[size] = '\0';
        runCommand(line);
      }
      size = 0;
      tooLong = false;
    } else if (value >= 0x20 && value <= 0x7e) {
      if (size < sizeof(line) - 1) {
        line[size++] = static_cast<char>(value);
      } else {
        tooLong = true;
      }
    } else if (value == '\t' && size < sizeof(line) - 1) {
      line[size++] = ' ';
    }
  }
}

bool ledOn = false;

void setLed(bool on) {
  if (on != ledOn) {
    ledOn = on;
    digitalWrite(PinLed, on ? LOW : HIGH);
  }
}

void serviceLed() {
  if (radioState == RadioState::Transmit) {
    setLed(true);
    return;
  }
  const uint32_t now = millis();
  if (radioState == RadioState::Offline) {
    setLed((now % 300U) < 150U);
  } else if (handleOf(bleSession.load()) != NoConnection) {
    setLed((now % 3000U) < 40U);
  } else {
    setLed((now % 1000U) < 80U);
  }
}

void serviceIdleSleep() {
  if (handleOf(bleSession.load()) != NoConnection) {
    lastActivityAt = millis();
    return;
  }
  if (radioState == RadioState::Transmit || millis() - lastActivityAt < BleIdleSleepMs) {
    return;
  }
  Serial.println("BLE idle timeout (60s); entering deep sleep until reset");
  Serial.flush();
  delay(20);
  if (bleStarted) {
    NimBLEDevice::getAdvertising()->stop();
    NimBLEDevice::deinit(false);
  }
  radio.standby();
  radio.sleep();
  SPI.end();
  setLed(false);
  pinMode(PinNss, OUTPUT);
  digitalWrite(PinNss, HIGH);
  pinMode(PinReset, OUTPUT);
  digitalWrite(PinReset, HIGH);
  gpio_hold_en(static_cast<gpio_num_t>(PinLed));
  gpio_hold_en(static_cast<gpio_num_t>(PinNss));
  gpio_hold_en(static_cast<gpio_num_t>(PinReset));
  gpio_deep_sleep_hold_en();
  esp_sleep_disable_wakeup_source(ESP_SLEEP_WAKEUP_ALL);
  esp_deep_sleep_start();
}

}  // namespace

void setup() {
  setCpuFrequencyMhz(80);
  gpio_hold_dis(static_cast<gpio_num_t>(PinLed));
  gpio_hold_dis(static_cast<gpio_num_t>(PinNss));
  gpio_hold_dis(static_cast<gpio_num_t>(PinReset));
  gpio_deep_sleep_hold_dis();
  pinMode(PinLed, OUTPUT);
  digitalWrite(PinLed, HIGH);
  Serial.begin(115200);
  Serial.setTxTimeoutMs(5);
  SPI.begin(PinSck, PinMiso, PinMosi, PinNss);
  loadProfile();
  configureRadio(profile);
  bleStarted = startBle();
  if (!bleStarted) {
    Serial.println("BLE START ERROR");
  }
  lastActivityAt = millis();
  lastTrafficAt = lastActivityAt;
  status();
}

void loop() {
  serviceRadio();
  serviceUsb();
  serviceBle();
  serviceIdleSleep();
  serviceLed();
  const bool busy = radioState == RadioState::Transmit ||
      (bleInput && uxQueueMessagesWaiting(bleInput) > 0) ||
      (millis() - lastTrafficAt < ActiveLoopHoldMs);
  delay(busy ? 1 : 6);
}

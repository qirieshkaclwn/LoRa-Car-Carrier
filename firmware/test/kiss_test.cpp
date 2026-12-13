// SPDX-License-Identifier: GPL-3.0-only
#include <algorithm>
#include <cassert>
#include <cstring>
#include <vector>

#include "kiss.h"

namespace {

using Bytes = std::vector<uint8_t>;

std::vector<Bytes> receive(kiss::Parser& parser, const Bytes& wire, size_t blockSize) {
  std::vector<Bytes> result;
  for (size_t offset = 0; offset < wire.size(); offset += blockSize) {
    const size_t length = std::min(blockSize, wire.size() - offset);
    for (size_t i = 0; i < length; ++i) {
      kiss::Frame frame;
      if (parser.push(wire[offset + i], frame)) {
        Bytes contents{frame.command};
        contents.insert(contents.end(), frame.data, frame.data + frame.size);
        result.push_back(contents);
      }
    }
  }
  return result;
}

Bytes encode(uint8_t command, const Bytes& payload) {
  uint8_t output[kiss::MaxEncoded];
  const size_t size = kiss::encode(command, payload.data(), payload.size(), output);
  return Bytes(output, output + size);
}

void escapingAndMtu() {
  Bytes payload(24, 0x44);
  payload[17] = kiss::End;  // The escape and its code land in different BLE writes.
  payload[23] = kiss::Escape;
  const Bytes wire = encode(kiss::Data, payload);
  assert(wire[19] == kiss::Escape && wire[20] == kiss::EscapedEnd);
  Bytes expected{kiss::Data};
  expected.insert(expected.end(), payload.begin(), payload.end());
  for (size_t block : {1, 20, 182}) {
    kiss::Parser parser;
    assert(receive(parser, wire, block) == std::vector<Bytes>{expected});
  }
}

void limitsAndResync() {
  const Bytes largest(kiss::MaxPayload, kiss::End);
  const Bytes wire = encode(kiss::Data, largest);
  assert(wire.size() == kiss::MaxEncoded);
  kiss::Parser parser;
  const auto decoded = receive(parser, wire, 20);
  assert(decoded.size() == 1 && decoded[0].size() == kiss::MaxPayload + 1);
  assert(memcmp(decoded[0].data() + 1, largest.data(), largest.size()) == 0);

  Bytes oversized{kiss::End, kiss::Data};
  oversized.resize(kiss::MaxPayload + 3, 0xab);
  oversized.push_back(kiss::End);
  assert(receive(parser, oversized, 20).empty());
  assert(encode(kiss::Data, Bytes(kiss::MaxPayload + 1, 0xab)).empty());
  assert(receive(parser, {kiss::End, kiss::Data, kiss::Escape, 0xff, kiss::End}, 20).empty());
  assert(receive(parser, {kiss::End, kiss::Data, kiss::Escape, kiss::End}, 20).empty());
  const std::vector<Bytes> expected{{kiss::Data, 0x42}};
  assert(receive(parser, encode(kiss::Data, {0x42}), 20) == expected);
}

void reconnectDiscardsPartialFrame() {
  kiss::Parser parser;
  assert(receive(parser, {kiss::End, kiss::Data, 0xab, kiss::Escape}, 20).empty());
  parser.reset();
  assert(receive(parser, {kiss::EscapedEnd, 0xab, kiss::End}, 20).empty());
  const std::vector<Bytes> expected{{kiss::Data, 0x33}, {kiss::Data, 0x44}};
  assert(receive(parser, {kiss::End, 0x00, 0x33, kiss::End, 0x00, 0x44, kiss::End}, 20) == expected);
}

void talkieSignalAndConfiguration() {
  uint8_t report[4];
  kiss::writeI16(report, -110);
  kiss::writeI16(report + 2, -875);
  const Bytes expected{kiss::End, kiss::SignalReport, 0xff, 0x92, 0xfc, 0x95, kiss::End};
  assert(encode(kiss::SignalReport, Bytes(report, report + sizeof(report))) == expected);

  // Codec2 Talkie 2.4 uses Java ByteBuffer's big-endian layout for SetHardware.
  const Bytes config{0x19, 0xdd, 0x24, 0x80, 0x19, 0xdd, 0x24, 0x80, 0, 0, 2,
                     0, 1, 0xe8, 0x48, 0, 7, 0, 5, 0, 0x12, 1,
                     0, 0, 0x12, 0xc0, 0, 0, 4, 0xb0, 0, 0, 0x25, 0xe4};
  assert(config.size() == 34);
  assert(kiss::readU32(config.data()) == 433923200);
  assert(kiss::readU16(config.data() + 9) == 2);
  assert(kiss::readU32(config.data() + 11) == 125000);
  assert(kiss::readU16(config.data() + 19) == 0x12);
  kiss::Parser parser;
  Bytes expectedConfig{kiss::SetHardware};
  expectedConfig.insert(expectedConfig.end(), config.begin(), config.end());
  assert(receive(parser, encode(kiss::SetHardware, config), 20) == std::vector<Bytes>{expectedConfig});

  const char logLine[] = "PROFILE 433920000 Hz";
  assert(receive(parser, encode(kiss::Log, {}), 1) == std::vector<Bytes>{{kiss::Log}});
  const Bytes logPayload(logLine, logLine + sizeof(logLine) - 1);
  Bytes expectedLog{kiss::Log};
  expectedLog.insert(expectedLog.end(), logPayload.begin(), logPayload.end());
  assert(receive(parser, encode(kiss::Log, logPayload), 20) == std::vector<Bytes>{expectedLog});
}

}  // namespace

int main() {
  escapingAndMtu();
  limitsAndResync();
  reconnectDiscardsPartialFrame();
  talkieSignalAndConfiguration();
}

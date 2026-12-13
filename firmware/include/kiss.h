// SPDX-License-Identifier: GPL-3.0-only
// BLE KISS wire format from sh123/esp32_loraprs.
#pragma once

#include <stddef.h>
#include <stdint.h>

namespace kiss {

constexpr uint8_t End = 0xc0;
constexpr uint8_t Escape = 0xdb;
constexpr uint8_t EscapedEnd = 0xdc;
constexpr uint8_t EscapedEscape = 0xdd;
constexpr uint8_t Data = 0x00;
constexpr uint8_t SetHardware = 0x06;
constexpr uint8_t SignalReport = 0x07;
constexpr uint8_t Log = 0x0a;
constexpr size_t MaxPayload = 255;
constexpr size_t MaxEncoded = 2 * MaxPayload + 3;

struct Frame {
  uint8_t command;
  const uint8_t* data;
  size_t size;
};

class Parser {
 public:
  void reset() {
    length_ = 0;
    state_ = State::Waiting;
  }

  // The view stays valid until the next byte is pushed.
  bool push(uint8_t value, Frame& frame) {
    if (value == End) {
      const bool complete = state_ == State::Reading && length_ > 0;
      if (complete) {
        frame = {buffer_[0], buffer_ + 1, length_ - 1};
      }
      length_ = 0;
      state_ = State::Reading;
      return complete;
    }
    if (state_ == State::Waiting) {
      return false;
    }
    if (state_ == State::Escaped) {
      if (value == EscapedEnd) {
        value = End;
      } else if (value == EscapedEscape) {
        value = Escape;
      } else {
        reset();
        return false;
      }
      state_ = State::Reading;
    } else if (value == Escape) {
      state_ = State::Escaped;
      return false;
    }
    if (length_ == sizeof(buffer_)) {
      reset();
      return false;
    }
    buffer_[length_++] = value;
    return false;
  }

 private:
  enum class State { Waiting, Reading, Escaped };
  uint8_t buffer_[MaxPayload + 1]{};
  size_t length_ = 0;
  State state_ = State::Waiting;
};

// Commands used here are single unescaped bytes.
inline size_t encode(uint8_t command, const uint8_t* data, size_t size,
                     uint8_t (&output)[MaxEncoded]) {
  if (size > MaxPayload || command == End || command == Escape) {
    return 0;
  }
  size_t written = 0;
  output[written++] = End;
  output[written++] = command;
  for (size_t index = 0; index < size; ++index) {
    const uint8_t value = data[index];
    if (value == End || value == Escape) {
      output[written++] = Escape;
      output[written++] = value == End ? EscapedEnd : EscapedEscape;
    } else {
      output[written++] = value;
    }
  }
  output[written++] = End;
  return written;
}

inline uint16_t readU16(const uint8_t* data) {
  return (uint16_t(data[0]) << 8) | data[1];
}

inline uint32_t readU32(const uint8_t* data) {
  return (uint32_t(readU16(data)) << 16) | readU16(data + 2);
}

inline void writeI16(uint8_t* data, int16_t value) {
  const uint16_t wire = static_cast<uint16_t>(value);
  data[0] = wire >> 8;
  data[1] = wire & 0xff;
}

}  // namespace kiss

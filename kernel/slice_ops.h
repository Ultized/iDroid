// SPDX-License-Identifier: GPL-3.0-or-later

// The instructions of the slice that no processor of the host runs, done in software: the
// one-source instructions of Armv8.7-A's FEAT_CSSC (ctz, cnt and abs). Nothing of the
// guest's process here, so that tests/host/sliceopstest.cpp runs the same code.
#pragma once
#include <cstdint>

namespace idroid::slice_ops {

// The one-source space of the slice: 32-bit at 0x5ac0 and 64-bit at 0xdac0. The opcode is
// in bits 15:10, the source in bits 9:5 and the result in bits 4:0; the bits 20:16 are
// zero in it and the bit 16 is the one that tells the two halves of the 64-bit space
// apart: zero is the one-source family, one is the pointer authentication that shares
// the space. The rest of that space (rbit, rev16, rev32, rev, clz, cls) is of the base
// A64 and a processor runs it as it is, but the three of Armv8.7-A's FEAT_CSSC (ctz, cnt
// and abs, op 6, 7 and 8) no processor of the host runs yet.
//
// The compiler's own disassembler says what they are, and the guest's own code says what
// they mean: ctz counts the trailing zero bits of its source, cnt the bits that are set,
// and abs takes the absolute value. The plist encoder of the dyld uses the first of them
// to write the size of an integer (the byte count of the number is the number of its
// trailing zeros), and its byte stream is big-endian, so the rev of the 64-bit space (op 3)
// reverses the eight bytes of the whole register and not of the two halves.
constexpr uint32_t kSpace32 = 0x5ac00000u;
constexpr uint32_t kSpace64 = 0xdac00000u;

inline uint32_t space(uint32_t w) { return w & 0xffe1fc00u; }
inline uint32_t opcode(uint32_t w) { return (w >> 10) & 0x3fu; }
inline unsigned source(uint32_t w) { return (w >> 5) & 31u; }
inline unsigned result(uint32_t w) { return w & 31u; }

// Whether w is one of the three, and in which of the two spaces.
inline bool is_cssc(uint32_t w) {
  const uint32_t op = opcode(w);
  if (op < 6 || op > 8) return false;
  const uint32_t s = space(w);
  return s == kSpace32 + (op << 10) || s == kSpace64 + (op << 10);
}

// ctz: how many zero bits the source ends with (all of them, if it is zero).
inline uint32_t ctz32(uint32_t x) {
  if (!x) return 32;
  uint32_t n = 0;
  while (!(x & 1u)) {
    x >>= 1;
    ++n;
  }
  return n;
}
inline uint64_t ctz64(uint64_t x) {
  if (!x) return 64;
  uint64_t n = 0;
  while (!(x & 1u)) {
    x >>= 1;
    ++n;
  }
  return n;
}

// cnt: how many bits of the source are set.
inline uint32_t cnt32(uint32_t x) {
  uint32_t n = 0;
  while (x) {
    n += x & 1u;
    x >>= 1;
  }
  return n;
}
inline uint64_t cnt64(uint64_t x) {
  uint64_t n = 0;
  while (x) {
    n += x & 1u;
    x >>= 1;
  }
  return n;
}

// abs: the absolute value (the smallest negative number has none, and stays as it is).
inline uint32_t abs32(uint32_t x) { return (x & 0x80000000u) ? 0u - x : x; }
inline uint64_t abs64(uint64_t x) {
  return (x & 0x8000000000000000ull) ? 0ull - x : x;
}

// The compare and select of the slice: the four kinds of the minimum and the maximum of
// FEAT_CSSC. The opcode is 24 (the greater one, signed), 25 (the greater one, unsigned),
// 26 (the lesser one, signed) and 27 (the lesser one, unsigned). The compiler's own
// assembler says so: smax x4,x5,x6 is 0x9ac660a4, umax x4,x5,x6 is 0x9ac664a4,
// smin x4,x5,x6 is 0x9ac668a4 and umin x4,x5,x6 is 0x9ac66ca4.
//
// These instructions produce the value and nothing else: they do not write the flags
// (Armv8.7-A, FEAT_CSSC: "the CSSC instructions do not mutate flags"). The compiler
// emits them exactly where the flags of an earlier compare must survive, so the kernel
// must not touch the flags either.
inline bool cssc_signed(unsigned op) { return (op & 1) == 0; }        // 24 and 26
inline bool cssc_takes_greater(unsigned op) { return (op & 2) == 0; }  // 24 and 25

// The value of the instruction: the greater or the lesser of the two, signed or unsigned.
// The 32-bit form compares the lower halves only, and its result is 32 bits wide.
inline uint64_t cssc_minmax(unsigned op, uint64_t a, uint64_t b, bool is64) {
  if (!is64) {
    a = static_cast<uint32_t>(a);
    b = static_cast<uint32_t>(b);
  }
  bool a_less;
  if (is64) {
    a_less = cssc_signed(op) ? static_cast<int64_t>(a) < static_cast<int64_t>(b) : a < b;
  } else {
    const uint32_t x = static_cast<uint32_t>(a), y = static_cast<uint32_t>(b);
    a_less = cssc_signed(op) ? static_cast<int32_t>(x) < static_cast<int32_t>(y) : x < y;
  }
  if (cssc_takes_greater(op)) return a_less ? b : a;
  return a_less ? a : b;
}

// The immediate form of the same four (0x11c0 and 0x91c0). Its layout is not the one of
// the register form: the four kinds are in bits 20:18 (0 smax, 1 umax, 2 smin, 3 umin,
// the same four in the same order) and the immediate is in bits 17:10, eight bits wide.
// The two signed kinds take the immediate as a signed number and the two unsigned kinds
// as an unsigned one; bit 31 says whether the instruction is the 64-bit form.
//
// The compiler of the A20 Pro is the judge, and it says that six bits are too few:
// umax w8,w8,#0x40 is 0x11c50108 (the immediate 64), smax w8,w8,#-1 is 0x11c3fd08 (the
// immediate 255, that is -1), smax w8,w8,#-0x80 is 0x11c20108 (the immediate 128, that is
// -128) and umin w8,w8,#0x03 is 0x11cc0d08. Six bits cannot hold 64, so a decoder that
// reads the immediate in bits 15:10 loses the top two bits of every immediate that is
// not small, and reads the negative ones as positive garbage.
inline unsigned cssc_imm_kind(uint32_t w) { return (w >> 18) & 7u; }
inline unsigned cssc_imm8(uint32_t w) { return (w >> 10) & 0xffu; }

// The immediate as the operand it is: signed for smax and smin, unsigned for umax and umin.
inline uint64_t cssc_imm_value(uint32_t w) {
  const unsigned op = 24 + cssc_imm_kind(w);
  const unsigned imm8 = cssc_imm8(w);
  if (cssc_signed(op)) {
    return static_cast<uint64_t>(static_cast<int64_t>(static_cast<int8_t>(imm8)));
  }
  return static_cast<uint64_t>(imm8);
}

// The value of the instruction with an immediate: the word itself carries the second
// operand, so the word is all the kernel needs.
inline uint64_t cssc_minmax_imm(uint32_t w, uint64_t value) {
  return cssc_minmax(24 + cssc_imm_kind(w), value, cssc_imm_value(w),
                      (w & 0x80000000u) != 0);
}

// A base A64 replacement for hot FEAT_CSSC instructions. Return the
// number of words before the branch back, or zero to keep emulating.
// One slot includes space for that branch.
constexpr unsigned kCsscWords = 8;
inline unsigned emit_cssc(uint32_t* stub, uint32_t w) {
  const uint32_t sf = w & 0x80000000u;
  const unsigned rd = result(w), rn = source(w);
  if (rd == 31) return 0;
  if ((w & 0x7ffffc00u) == 0x5ac01800u) {  // CTZ
    stub[0] = sf | 0x5ac00000u | (rn << 5) | rd;  // rbit Rd, Rn
    stub[1] = sf | 0x5ac01000u | (rd << 5) | rd;  // clz Rd, Rd
    return 2;
  }
  if ((w & 0x7ffffc00u) == 0x5ac01c00u) {  // CNT
    // Preserve the entire vector, including the high half. FMOV to S0
    // zeroes the high bytes, so both widths use the same reduction.
    stub[0] = 0x3c970fe0u;  // str q0, [sp, #-144]!
    stub[1] = (sf ? 0x9e670000u : 0x1e270000u) | (rn << 5);  // fmov d0, Xn or fmov s0, Wn
    stub[2] = 0x0e205800u;  // cnt v0.8b, v0.8b
    stub[3] = 0x0e31b800u;  // addv b0, v0.8b
    stub[4] = 0x0e013c00u | rd;  // umov Wd, v0.b[0]
    stub[5] = 0x3cc907e0u;  // ldr q0, [sp], #144
    return 6;
  }
  const bool imm = (w & 0x7ff00000u) == 0x11c00000u;
  if (!imm && (w & 0x7fe0f000u) != 0x1ac06000u) return 0;
  unsigned rm = (w >> 16) & 31;
  // Preserve NZCV even when Rd aliases a source. Spill scratch registers
  // below the 128-byte Darwin red zone, keeping SP 16-byte aligned.
  unsigned tmp = 9;
  while (tmp == rd || tmp == rn || (!imm && tmp == rm)) ++tmp;
  if (imm) {
    rm = tmp + 1;
    while (rm == rd || rm == rn) ++rm;
  }
  const unsigned kind = imm ? cssc_imm_kind(w) : opcode(w) - 24;
  constexpr unsigned cond[] = {10, 2, 13, 9};  // GE, HS, LE, LS
  unsigned n = 0;
  stub[n++] = (imm ? 0xa9b703e0u | (rm << 10) : 0xf8170fe0u) | tmp;  // stp/str [sp, #-144]!
  stub[n++] = 0xd53b4200u | tmp;  // mrs Xt, NZCV
  if (imm) {
    const auto value = cssc_imm_value(w);
    stub[n++] = sf | (value > 255 ? 0x12800000u | (uint32_t(~value) << 5)
                                  : 0x52800000u | (uint32_t(value) << 5)) | rm;  // movn/movz
  }
  const uint32_t operands = sf | (rm << 16) | (rn << 5);
  stub[n++] = 0x6b00001fu | operands;  // cmp Rn, Rm
  stub[n++] = 0x1a800000u | operands | (cond[kind] << 12) | rd;  // csel
  stub[n++] = 0xd51b4200u | tmp;  // msr NZCV, Xt
  stub[n++] = (imm ? 0xa8c903e0u | (rm << 10) : 0xf84907e0u) | tmp;  // ldp/ldr [sp], #144
  return n;
}

}  // namespace idroid::slice_ops

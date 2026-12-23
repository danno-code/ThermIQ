/**
 * Pure ISO/IEC 18004 Byte-Mode QR Code encoder (ECC Level L, Versions 1–6).
 * Supports UTF-8 payloads up to 134 bytes with zero external dependencies.
 */

export type QrMatrix = {
  version: number
  size: number
  modules: boolean[][]
}

type VersionSpec = {
  version: number
  size: number
  dataCodewordsPerBlock: number
  ecCodewordsPerBlock: number
  blockCount: number
  alignmentCenters: number[]
}

const VERSION_SPECS: VersionSpec[] = [
  { version: 1, size: 21, dataCodewordsPerBlock: 19, ecCodewordsPerBlock: 7, blockCount: 1, alignmentCenters: [] },
  { version: 2, size: 25, dataCodewordsPerBlock: 34, ecCodewordsPerBlock: 10, blockCount: 1, alignmentCenters: [6, 18] },
  { version: 3, size: 29, dataCodewordsPerBlock: 55, ecCodewordsPerBlock: 15, blockCount: 1, alignmentCenters: [6, 22] },
  { version: 4, size: 33, dataCodewordsPerBlock: 80, ecCodewordsPerBlock: 20, blockCount: 1, alignmentCenters: [6, 26] },
  { version: 5, size: 37, dataCodewordsPerBlock: 108, ecCodewordsPerBlock: 26, blockCount: 1, alignmentCenters: [6, 30] },
  { version: 6, size: 41, dataCodewordsPerBlock: 68, ecCodewordsPerBlock: 18, blockCount: 2, alignmentCenters: [6, 34] },
]

// GF(256) exp/log tables with primitive polynomial 0x11D
const GF_EXP = new Uint8Array(512)
const GF_LOG = new Uint8Array(256)
{
  let x = 1
  for (let i = 0; i < 255; i++) {
    GF_EXP[i] = x
    GF_LOG[x] = i
    x <<= 1
    if (x & 0x100) x ^= 0x11d
  }
  for (let i = 255; i < 512; i++) {
    GF_EXP[i] = GF_EXP[i - 255]
  }
}

function gfMul(a: number, b: number): number {
  if (a === 0 || b === 0) return 0
  return GF_EXP[GF_LOG[a] + GF_LOG[b]]
}

function rsGeneratorPoly(degree: number): number[] {
  let poly = [1]
  for (let i = 0; i < degree; i++) {
    const next = new Array<number>(poly.length + 1).fill(0)
    const root = GF_EXP[i]
    for (let j = 0; j < poly.length; j++) {
      next[j] ^= poly[j]
      next[j + 1] ^= gfMul(poly[j], root)
    }
    poly = next
  }
  return poly
}

function rsComputeEcc(data: number[], ecLen: number): number[] {
  const gen = rsGeneratorPoly(ecLen)
  const remainder = new Array<number>(ecLen).fill(0)
  for (const byte of data) {
    const factor = byte ^ remainder[0]
    remainder.shift()
    remainder.push(0)
    for (let i = 0; i < ecLen; i++) {
      remainder[i] ^= gfMul(gen[i + 1], factor)
    }
  }
  return remainder
}

function pickVersion(byteLength: number): VersionSpec {
  // Byte mode overhead: 4-bit mode + 8-bit count (V1..V9) = 12 bits -> 2 bytes reserved.
  for (const spec of VERSION_SPECS) {
    const totalDataBytes = spec.dataCodewordsPerBlock * spec.blockCount
    if (byteLength + 2 <= totalDataBytes) return spec
  }
  throw new Error(`QR payload too long (${byteLength} bytes; max 134 bytes)`)
}

function encodeDataCodewords(bytes: Uint8Array, spec: VersionSpec): number[] {
  const bits: number[] = []
  const pushBits = (value: number, len: number) => {
    for (let i = len - 1; i >= 0; i--) {
      bits.push((value >>> i) & 1)
    }
  }

  // Byte mode indicator = 0100, 8-bit length (valid for V1..V9)
  pushBits(0b0100, 4)
  pushBits(bytes.length, 8)
  for (const b of bytes) pushBits(b, 8)

  const totalDataBits = spec.dataCodewordsPerBlock * spec.blockCount * 8
  const terminatorLen = Math.min(4, totalDataBits - bits.length)
  pushBits(0, terminatorLen)
  while (bits.length % 8 !== 0) bits.push(0)

  const codewords: number[] = []
  for (let i = 0; i < bits.length; i += 8) {
    let byte = 0
    for (let j = 0; j < 8; j++) byte = (byte << 1) | bits[i + j]
    codewords.push(byte)
  }

  const pads = [0xec, 0x11]
  let padIdx = 0
  const targetLen = spec.dataCodewordsPerBlock * spec.blockCount
  while (codewords.length < targetLen) {
    codewords.push(pads[padIdx % 2])
    padIdx++
  }
  return codewords
}

function interleaveWithEcc(dataCodewords: number[], spec: VersionSpec): number[] {
  const dataBlocks: number[][] = []
  const eccBlocks: number[][] = []
  for (let b = 0; b < spec.blockCount; b++) {
    const start = b * spec.dataCodewordsPerBlock
    const block = dataCodewords.slice(start, start + spec.dataCodewordsPerBlock)
    dataBlocks.push(block)
    eccBlocks.push(rsComputeEcc(block, spec.ecCodewordsPerBlock))
  }
  const result: number[] = []
  for (let i = 0; i < spec.dataCodewordsPerBlock; i++) {
    for (let b = 0; b < spec.blockCount; b++) result.push(dataBlocks[b][i])
  }
  for (let i = 0; i < spec.ecCodewordsPerBlock; i++) {
    for (let b = 0; b < spec.blockCount; b++) result.push(eccBlocks[b][i])
  }
  return result
}

function formatInfoBits(mask: number): number {
  // ECC Level L = 0b01
  const data = (0b01 << 3) | mask
  let rem = data << 10
  for (let i = 14; i >= 10; i--) {
    if ((rem >>> i) & 1) rem ^= 0x537 << (i - 10)
  }
  return ((data << 10) | rem) ^ 0x5412
}

function maskPredicate(mask: number, r: number, c: number): boolean {
  switch (mask) {
    case 0: return (r + c) % 2 === 0
    case 1: return r % 2 === 0
    case 2: return c % 3 === 0
    case 3: return (r + c) % 3 === 0
    case 4: return (Math.floor(r / 2) + Math.floor(c / 3)) % 2 === 0
    case 5: return ((r * c) % 2) + ((r * c) % 3) === 0
    case 6: return (((r * c) % 2) + ((r * c) % 3)) % 2 === 0
    default: return (((r + c) % 2) + ((r * c) % 3)) % 2 === 0
  }
}

function computePenalty(grid: boolean[][], size: number): number {
  let penalty = 0
  // Rule 1: consecutive runs of same color (5+)
  for (let r = 0; r < size; r++) {
    let run = 1
    for (let c = 1; c < size; c++) {
      if (grid[r][c] === grid[r][c - 1]) {
        run++
        if (run === 5) penalty += 3
        else if (run > 5) penalty += 1
      } else run = 1
    }
  }
  for (let c = 0; c < size; c++) {
    let run = 1
    for (let r = 1; r < size; r++) {
      if (grid[r][c] === grid[r - 1][c]) {
        run++
        if (run === 5) penalty += 3
        else if (run > 5) penalty += 1
      } else run = 1
    }
  }
  // Rule 2: 2x2 blocks
  for (let r = 0; r < size - 1; r++) {
    for (let c = 0; c < size - 1; c++) {
      const v = grid[r][c]
      if (grid[r][c + 1] === v && grid[r + 1][c] === v && grid[r + 1][c + 1] === v) {
        penalty += 3
      }
    }
  }
  // Rule 4: dark module balance
  let dark = 0
  for (let r = 0; r < size; r++) {
    for (let c = 0; c < size; c++) if (grid[r][c]) dark++
  }
  const pct = (dark * 100) / (size * size)
  const k = Math.floor(Math.abs(pct - 50) / 5)
  penalty += k * 10
  return penalty
}

function buildMatrixForMask(spec: VersionSpec, allCodewords: number[], mask: number): { grid: boolean[][]; penalty: number } {
  const size = spec.size
  const grid: boolean[][] = Array.from({ length: size }, () => new Array<boolean>(size).fill(false))
  const isFunc: boolean[][] = Array.from({ length: size }, () => new Array<boolean>(size).fill(false))

  const setFunc = (r: number, c: number, dark: boolean) => {
    if (r < 0 || c < 0 || r >= size || c >= size) return
    grid[r][c] = dark
    isFunc[r][c] = true
  }

  // Finder patterns + separators
  const placeFinder = (top: number, left: number) => {
    for (let dr = -1; dr <= 7; dr++) {
      for (let dc = -1; dc <= 7; dc++) {
        const r = top + dr
        const c = left + dc
        if (r < 0 || c < 0 || r >= size || c >= size) continue
        const inOuter = dr >= 0 && dr <= 6 && dc >= 0 && dc <= 6
        const onBorder = dr === 0 || dr === 6 || dc === 0 || dc === 6
        const inInner = dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4
        setFunc(r, c, inOuter && (onBorder || inInner))
      }
    }
  }
  placeFinder(0, 0)
  placeFinder(0, size - 7)
  placeFinder(size - 7, 0)

  // Timing patterns
  for (let i = 8; i < size - 8; i++) {
    setFunc(6, i, i % 2 === 0)
    setFunc(i, 6, i % 2 === 0)
  }

  // Alignment patterns
  const centers = spec.alignmentCenters
  for (const cr of centers) {
    for (const cc of centers) {
      if ((cr === 6 && cc === 6) || (cr === 6 && cc === size - 7) || (cr === size - 7 && cc === 6)) continue
      for (let dr = -2; dr <= 2; dr++) {
        for (let dc = -2; dc <= 2; dc++) {
          const dark = Math.max(Math.abs(dr), Math.abs(dc)) !== 1
          setFunc(cr + dr, cc + dc, dark)
        }
      }
    }
  }

  // Dark module
  setFunc(size - 8, 8, true)

  // Reserve format info cells
  for (let i = 0; i <= 8; i++) {
    if (!isFunc[8][i]) setFunc(8, i, false)
    if (!isFunc[i][8]) setFunc(i, 8, false)
  }
  for (let i = 0; i < 8; i++) {
    setFunc(8, size - 1 - i, false)
    if (i < 7) setFunc(size - 1 - i, 8, false)
  }

  // Place data bits in upward/downward zig-zag column pairs
  let bitIndex = 0
  const totalBits = allCodewords.length * 8
  let upward = true
  for (let col = size - 1; col >= 1; col -= 2) {
    if (col === 6) col-- // Skip vertical timing pattern
    for (let step = 0; step < size; step++) {
      const r = upward ? size - 1 - step : step
      for (let dx = 0; dx < 2; dx++) {
        const c = col - dx
        if (isFunc[r][c]) continue
        let dark = false
        if (bitIndex < totalBits) {
          dark = ((allCodewords[bitIndex >>> 3] >>> (7 - (bitIndex & 7))) & 1) === 1
        }
        if (maskPredicate(mask, r, c)) dark = !dark
        grid[r][c] = dark
        bitIndex++
      }
    }
    upward = !upward
  }

  // Write format info (bit 14 = MSB, bit 0 = LSB)
  const fmt = formatInfoBits(mask)
  for (let i = 0; i <= 5; i++) setFunc(8, i, ((fmt >>> (14 - i)) & 1) === 1)
  setFunc(8, 7, ((fmt >>> 8) & 1) === 1)
  setFunc(8, 8, ((fmt >>> 7) & 1) === 1)
  setFunc(7, 8, ((fmt >>> 6) & 1) === 1)
  for (let i = 9; i < 15; i++) setFunc(14 - i, 8, ((fmt >>> (14 - i)) & 1) === 1)

  for (let i = 0; i < 8; i++) setFunc(8, size - 1 - i, ((fmt >>> i) & 1) === 1)
  for (let i = 0; i < 7; i++) setFunc(size - 1 - i, 8, ((fmt >>> (14 - i)) & 1) === 1)

  return { grid, penalty: computePenalty(grid, size) }
}

export function encodeQrCode(text: string): QrMatrix {
  const bytes = new TextEncoder().encode(text)
  const spec = pickVersion(bytes.length)
  const dataCodewords = encodeDataCodewords(bytes, spec)
  const allCodewords = interleaveWithEcc(dataCodewords, spec)

  let bestMask = 0
  let best = buildMatrixForMask(spec, allCodewords, 0)
  for (let mask = 1; mask < 8; mask++) {
    const candidate = buildMatrixForMask(spec, allCodewords, mask)
    if (candidate.penalty < best.penalty) {
      best = candidate
      bestMask = mask
    }
  }
  void bestMask
  return { version: spec.version, size: spec.size, modules: best.grid }
}

import assert from 'node:assert/strict'
import test from 'node:test'
import { encodeQrCode } from './qrCode.ts'

test('encodeQrCode produces valid finder patterns and version sizing for Party Board URL', () => {
  const qr = encodeQrCode('http://thermiq.example.net:8081/?view=party')
  assert.ok(qr.version >= 3 && qr.version <= 6)
  assert.equal(qr.size, 17 + qr.version * 4)
  assert.equal(qr.modules.length, qr.size)
  assert.equal(qr.modules[0].length, qr.size)

  // Verify all three 7x7 finder corners are dark on outer borders and inner 3x3 center.
  const corners: [number, number][] = [[0, 0], [0, qr.size - 7], [qr.size - 7, 0]]
  for (const [r0, c0] of corners) {
    assert.equal(qr.modules[r0][c0], true)
    assert.equal(qr.modules[r0 + 6][c0 + 6], true)
    assert.equal(qr.modules[r0 + 3][c0 + 3], true)
    assert.equal(qr.modules[r0 + 1][c0 + 1], false)
  }

  // Dark module at (4*version + 9, 8)
  assert.equal(qr.modules[qr.size - 8][8], true)
})

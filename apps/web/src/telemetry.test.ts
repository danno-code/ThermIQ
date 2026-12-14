import assert from 'node:assert/strict'
import { test } from 'node:test'
import { batteryStatus, formatTemperature, probeLabel, type Reading } from './telemetry.ts'

function batteryReading(overrides: Partial<Reading> = {}): Reading {
  return {
    probe_id: 'probe-1',
    sensor_id: 'probe-1/battery_percent',
    sensor_type: 'battery',
    sensor_index: null,
    temperature_c: null,
    battery_percent: 87,
    measured_at: '2026-11-28T20:00:00Z',
    quality: 'valid',
    ...overrides,
  }
}

test('displays Celsius and Fahrenheit using Celsius inputs', () => {
  assert.equal(formatTemperature(0, 'C'), '0.0°C')
  assert.equal(formatTemperature(0, 'F'), '32.0°F')
  assert.equal(formatTemperature(-40, 'F'), '-40.0°F')
})

test('does not render missing or invalid data as a temperature', () => {
  assert.equal(formatTemperature(null, 'F'), 'Unavailable')
  assert.equal(formatTemperature(Number.NaN, 'C'), 'Unavailable')
})

test('resolves probe display labels while preserving probe IDs as fallback', () => {
  const names = { 'aa:bb:cc:dd:ee:01': 'Probe 1' }
  assert.equal(probeLabel('aa:bb:cc:dd:ee:01', names), 'Probe 1')
  assert.equal(probeLabel('aa:bb:cc:dd:ee:02', names), 'aa:bb:cc:dd:ee:02')
})

test('formats probe battery status for valid, low, stale, and missing readings', () => {
  assert.equal(batteryStatus(undefined), undefined)
  assert.deepEqual(batteryStatus(batteryReading({ battery_percent: 86.6 })), {
    percent: 87, text: '87%', label: 'Battery 87%', low: false, stale: false,
  })
  assert.deepEqual(batteryStatus(batteryReading({ battery_percent: 15 })), {
    percent: 15, text: '15%', label: 'Battery low: 15%', low: true, stale: false,
  })
  assert.deepEqual(batteryStatus(batteryReading({ quality: 'stale', battery_percent: 87 })), {
    percent: null, text: '--%', label: 'Battery unavailable', low: false, stale: true,
  })
  assert.deepEqual(batteryStatus(batteryReading({ quality: 'missing', battery_percent: null })), {
    percent: null, text: '--%', label: 'Battery unavailable', low: false, stale: true,
  })
})

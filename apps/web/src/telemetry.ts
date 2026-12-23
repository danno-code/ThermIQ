type SensorType = 'food_core' | 'internal_shaft' | 'ambient' | 'battery' | 'device_diagnostic' | 'unknown'

export type Reading = {
  probe_id: string
  sensor_id: string
  sensor_type: SensorType
  sensor_index: number | null
  temperature_c: number | null
  battery_percent?: number | null
  measured_at: string
  quality: 'valid' | 'missing' | 'invalid' | 'stale' | 'unsupported'
}

export type CookMilestone = {
  id: string
  label: string
  kind: 'temp_c' | 'elapsed_minutes' | 'repeat_minutes'
  value: number
}

export type ProbeInfo = {
  id: string
  name: string
  food_type?: string | null
  target_temp_c?: number | null
  target_ambient_c?: number | null
  known_thickness_mm?: number | null
  prediction_started_at?: string | null
  resting_started_at?: string | null
  min_ambient_c?: number | null
  max_ambient_c?: number | null
  milestones?: CookMilestone[]
}

export type Snapshot = {
  source: 'simulator' | 'ble'
  device_id: string
  observed_at: string
  probes: ProbeInfo[]
  readings: Reading[]
  active_relay_role?: 'home' | 'travel' | null
}

export type Unit = 'C' | 'F'

export type BatteryStatus = {
  percent: number | null
  text: string
  label: string
  low: boolean
  stale: boolean
}

export function formatTemperature(celsius: number | null | undefined, unit: Unit): string {
  if (celsius == null || !Number.isFinite(celsius)) return 'Unavailable'
  const value = unit === 'F' ? celsius * 9 / 5 + 32 : celsius
  return `${value.toFixed(1)}°${unit}`
}

export function probeLabel(probeId: string, probeNames?: Record<string, string>): string {
  return probeNames?.[probeId] || probeId
}

export function batteryStatus(reading: Reading | undefined): BatteryStatus | undefined {
  if (!reading) return undefined
  if (reading.quality !== 'valid' || reading.battery_percent == null || !Number.isFinite(reading.battery_percent)) {
    return { percent: null, text: '--%', label: 'Battery unavailable', low: false, stale: true }
  }
  const percent = Math.max(0, Math.min(100, Math.round(reading.battery_percent)))
  const low = percent <= 15
  return {
    percent,
    text: `${percent}%`,
    label: low ? `Battery low: ${percent}%` : `Battery ${percent}%`,
    low,
    stale: false,
  }
}

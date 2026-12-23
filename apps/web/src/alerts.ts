import { celsiusToDisplay, type ProbePrediction } from './prediction.ts'
import type { Unit } from './telemetry.ts'

export const HEADS_UP_LEAD_MS = 2 * 60 * 1000
export const OFFLINE_ALERT_DELAY_MS = 60 * 1000

export type CookAlertKind =
  | 'heads_up'
  | 'target_reached'
  | 'probe_offline'
  | 'probe_overheat'
  | 'ambient_low'
  | 'ambient_high'
  | 'milestone_reached'

export type CookAlertEvent = {
  id: string
  kind: CookAlertKind
  probeId: string
  probeName: string
  title: string
  body: string
  triggeredAtMs: number
}

export type CookAlertTracker = {
  firedKeys: Set<string>
  unavailableSinceMs: Map<string, number>
  overheatLevel: Map<string, number>
  ambientLowSinceMs: Map<string, number>
  ambientHighSinceMs: Map<string, number>
  ambientEnteredBand: Set<string>
  ambientAlertActive: Map<string, 'low' | 'high' | null>
  initialized: boolean
}

export function createCookAlertTracker(): CookAlertTracker {
  return {
    firedKeys: new Set<string>(),
    unavailableSinceMs: new Map<string, number>(),
    overheatLevel: new Map<string, number>(),
    ambientLowSinceMs: new Map<string, number>(),
    ambientHighSinceMs: new Map<string, number>(),
    ambientEnteredBand: new Set<string>(),
    ambientAlertActive: new Map<string, 'low' | 'high' | null>(),
    initialized: false,
  }
}

function targetKeyFor(targetTempC: number | null): string {
  return targetTempC === null ? 'na' : targetTempC.toFixed(2)
}

/**
 * Evaluate active probe predictions and emit deduplicated alert events for:
 * 1. 'heads_up': <= 2 minutes remaining to target
 * 2. 'target_reached': core temperature reached target
 * 3. 'probe_offline': active On-heat probe unavailable for >= 60 seconds
 */
export function evaluateCookAlerts(
  predictions: Iterable<ProbePrediction>,
  tracker: CookAlertTracker,
  nowMs: number,
  unit: Unit,
): CookAlertEvent[] {
  const events: CookAlertEvent[] = []
  const isFirstPass = !tracker.initialized
  tracker.initialized = true

  const seenProbeIds = new Set<string>()

  for (const pred of predictions) {
    seenProbeIds.add(pred.probeId)
    if (pred.startedAtMs === null) {
      tracker.unavailableSinceMs.delete(pred.probeId)
      continue
    }

    const sessionKey = `${pred.probeId}:${pred.startedAtMs}:${targetKeyFor(pred.targetTempC)}`

    // 1. Offline / stale check on an active On-heat cook
    if (pred.state === 'unavailable') {
      let since = tracker.unavailableSinceMs.get(pred.probeId)
      if (since === undefined) {
        since = nowMs
        tracker.unavailableSinceMs.set(pred.probeId, since)
      }
      const offlineKey = `probe_offline:${pred.probeId}:${since}`
      if (nowMs - since >= OFFLINE_ALERT_DELAY_MS && !tracker.firedKeys.has(offlineKey)) {
        tracker.firedKeys.add(offlineKey)
        events.push({
          id: offlineKey,
          kind: 'probe_offline',
          probeId: pred.probeId,
          probeName: pred.probeName,
          title: `${pred.probeName} offline`,
          body: `${pred.probeName} has not reported valid readings for over 1 minute during an active cook.`,
          triggeredAtMs: nowMs,
        })
      }
      continue
    }

    // Probe has fresh readings -> reset offline timer so future outages can alert again.
    tracker.unavailableSinceMs.delete(pred.probeId)

    if (pred.targetTempC === null) continue
    const targetDisplay = `${celsiusToDisplay(pred.targetTempC, unit)}°${unit}`

    // 2. Target reached (including carryover crossing while resting off heat)
    const reachedKey = `target_reached:${sessionKey}`
    if (pred.state === 'reached' || (pred.state === 'resting' && pred.targetReached)) {
      if (isFirstPass) {
        // Seed already-finished cooks when alerts are first armed so old finished probes don't chime immediately.
        tracker.firedKeys.add(reachedKey)
        tracker.firedKeys.add(`heads_up:${sessionKey}`)
      } else if (!tracker.firedKeys.has(reachedKey)) {
        tracker.firedKeys.add(reachedKey)
        tracker.firedKeys.add(`heads_up:${sessionKey}`)
        const coreDisplay = pred.currentCoreC !== null
          ? ` (${celsiusToDisplay(pred.currentCoreC, unit)}°${unit})`
          : ''
        events.push({
          id: reachedKey,
          kind: 'target_reached',
          probeId: pred.probeId,
          probeName: pred.probeName,
          title: `${pred.probeName} reached ${targetDisplay}`,
          body: `${pred.probeName} reached target ${targetDisplay}${coreDisplay}.`,
          triggeredAtMs: nowMs,
        })
      }
      continue
    }

    // 3. 2-minute heads-up warning
    const headsUpKey = `heads_up:${sessionKey}`
    if (
      pred.state === 'estimated'
      && pred.remainingMs !== null
      && pred.remainingMs > 0
      && pred.remainingMs <= HEADS_UP_LEAD_MS
      && !tracker.firedKeys.has(headsUpKey)
      && !tracker.firedKeys.has(reachedKey)
    ) {
      tracker.firedKeys.add(headsUpKey)
      const mins = Math.max(1, Math.round(pred.remainingMs / 60_000))
      const coreDisplay = pred.currentCoreC !== null
        ? ` (currently ${celsiusToDisplay(pred.currentCoreC, unit)}°${unit})`
        : ''
      events.push({
        id: headsUpKey,
        kind: 'heads_up',
        probeId: pred.probeId,
        probeName: pred.probeName,
        title: `${pred.probeName} ~${mins}m from ${targetDisplay}`,
        body: `${pred.probeName} is about ${mins} min from ${targetDisplay}${coreDisplay}.`,
        triggeredAtMs: nowMs,
      })
    }
  }

  for (const trackedId of [...tracker.unavailableSinceMs.keys()]) {
    if (!seenProbeIds.has(trackedId)) {
      tracker.unavailableSinceMs.delete(trackedId)
    }
  }

  return events
}

/**
 * Evaluates F2 (SoC handle overheat), F3 (cooker ambient guardrails), and F10 (milestones)
 * from raw telemetry snapshot + probe metadata for live browser alerts.
 */
export function evaluateExtraCookAlerts(
  snapshot: import('./telemetry.ts').Snapshot,
  tracker: CookAlertTracker,
  nowMs: number,
  unit: Unit,
): CookAlertEvent[] {
  const events: CookAlertEvent[] = []
  const isFirstPass = !tracker.initialized
  for (const probe of snapshot.probes) {
    const readings = snapshot.readings.filter((r) => r.probe_id === probe.id)
    const soc = readings.find((r) => r.sensor_type === 'device_diagnostic' && r.quality === 'valid' && r.temperature_c != null)
    if (soc && soc.temperature_c != null) {
      const prev = tracker.overheatLevel.get(probe.id) ?? 0
      const label = `${celsiusToDisplay(soc.temperature_c, unit)}°${unit}`
      if (soc.temperature_c >= 95 && prev < 2) {
        tracker.overheatLevel.set(probe.id, 2)
        events.push({
          id: `probe_overheat:crit:${probe.id}:${Math.floor(nowMs / 60_000)}`,
          kind: 'probe_overheat',
          probeId: probe.id,
          probeName: probe.name,
          title: `${probe.name} CRITICAL handle overheat (${label})`,
          body: `Move ${probe.name} handle away from direct heat immediately.`,
          triggeredAtMs: nowMs,
        })
      } else if (soc.temperature_c >= 85 && prev < 1) {
        tracker.overheatLevel.set(probe.id, 1)
        events.push({
          id: `probe_overheat:warn:${probe.id}:${Math.floor(nowMs / 60_000)}`,
          kind: 'probe_overheat',
          probeId: probe.id,
          probeName: probe.name,
          title: `${probe.name} handle hot (${label})`,
          body: `${probe.name} handle electronics reached ${label}.`,
          triggeredAtMs: nowMs,
        })
      } else if (soc.temperature_c < 80 && prev > 0) {
        tracker.overheatLevel.set(probe.id, 0)
      }
    }

    if (!probe.prediction_started_at || probe.resting_started_at) {
      tracker.ambientLowSinceMs.delete(probe.id)
      tracker.ambientHighSinceMs.delete(probe.id)
      tracker.ambientAlertActive.delete(probe.id)
      continue
    }
    const startedMs = Date.parse(probe.prediction_started_at)
    if (!Number.isFinite(startedMs)) continue
    const elapsedMin = Math.max(0, (nowMs - startedMs) / 60_000)

    const amb = readings.find((r) => r.sensor_type === 'ambient' && r.quality === 'valid' && r.temperature_c != null)
    if (amb && amb.temperature_c != null && (probe.min_ambient_c != null || probe.max_ambient_c != null)) {
      const guardKey = `${probe.id}:${probe.prediction_started_at}`
      const inLow = probe.min_ambient_c == null || amb.temperature_c >= probe.min_ambient_c
      const inHigh = probe.max_ambient_c == null || amb.temperature_c <= probe.max_ambient_c
      if (inLow && inHigh) tracker.ambientEnteredBand.add(guardKey)
      const allowLow = tracker.ambientEnteredBand.has(guardKey) || elapsedMin >= 3
      const ambLabel = `${celsiusToDisplay(amb.temperature_c, unit)}°${unit}`
      if (probe.min_ambient_c != null && allowLow) {
        if (amb.temperature_c < probe.min_ambient_c) {
          const since = tracker.ambientLowSinceMs.get(probe.id) ?? nowMs
          tracker.ambientLowSinceMs.set(probe.id, since)
          if (nowMs - since >= 75_000 && tracker.ambientAlertActive.get(probe.id) !== 'low') {
            tracker.ambientAlertActive.set(probe.id, 'low')
            if (!isFirstPass) {
              events.push({
                id: `ambient_low:${probe.id}:${probe.prediction_started_at}:${Math.floor(nowMs / 60_000)}`,
                kind: 'ambient_low',
                probeId: probe.id,
                probeName: probe.name,
                title: `${probe.name} cooker low (${ambLabel})`,
                body: `Cooker ambient stayed below ${celsiusToDisplay(probe.min_ambient_c, unit)}°${unit}.`,
                triggeredAtMs: nowMs,
              })
            }
          }
        } else if (amb.temperature_c >= probe.min_ambient_c + 3) {
          tracker.ambientLowSinceMs.delete(probe.id)
          if (tracker.ambientAlertActive.get(probe.id) === 'low') tracker.ambientAlertActive.set(probe.id, null)
        }
      }
      if (probe.max_ambient_c != null) {
        if (amb.temperature_c > probe.max_ambient_c) {
          const since = tracker.ambientHighSinceMs.get(probe.id) ?? nowMs
          tracker.ambientHighSinceMs.set(probe.id, since)
          if (nowMs - since >= 30_000 && tracker.ambientAlertActive.get(probe.id) !== 'high') {
            tracker.ambientAlertActive.set(probe.id, 'high')
            if (!isFirstPass) {
              events.push({
                id: `ambient_high:${probe.id}:${probe.prediction_started_at}:${Math.floor(nowMs / 60_000)}`,
                kind: 'ambient_high',
                probeId: probe.id,
                probeName: probe.name,
                title: `${probe.name} flare-up (${ambLabel})`,
                body: `Cooker ambient exceeded ${celsiusToDisplay(probe.max_ambient_c, unit)}°${unit}.`,
                triggeredAtMs: nowMs,
              })
            }
          }
        } else if (amb.temperature_c <= probe.max_ambient_c - 3) {
          tracker.ambientHighSinceMs.delete(probe.id)
          if (tracker.ambientAlertActive.get(probe.id) === 'high') tracker.ambientAlertActive.set(probe.id, null)
        }
      }
    }

    const core = readings.find((r) => r.sensor_type === 'food_core' && r.quality === 'valid' && r.temperature_c != null)
    for (const ms of probe.milestones ?? []) {
      if (ms.kind === 'temp_c' && core?.temperature_c != null && core.temperature_c >= ms.value) {
        const key = `milestone:${probe.id}:${probe.prediction_started_at}:${ms.id}`
        if (isFirstPass) tracker.firedKeys.add(key)
        else if (!tracker.firedKeys.has(key)) {
          tracker.firedKeys.add(key)
          events.push({
            id: key,
            kind: 'milestone_reached',
            probeId: probe.id,
            probeName: probe.name,
            title: `${probe.name} · ${ms.label}`,
            body: `Reached ${celsiusToDisplay(ms.value, unit)}°${unit} (${celsiusToDisplay(core.temperature_c, unit)}°${unit}).`,
            triggeredAtMs: nowMs,
          })
        }
      } else if (ms.kind === 'elapsed_minutes' && elapsedMin >= ms.value) {
        const key = `milestone:${probe.id}:${probe.prediction_started_at}:${ms.id}`
        if (isFirstPass) tracker.firedKeys.add(key)
        else if (!tracker.firedKeys.has(key)) {
          tracker.firedKeys.add(key)
          events.push({
            id: key,
            kind: 'milestone_reached',
            probeId: probe.id,
            probeName: probe.name,
            title: `${probe.name} · ${ms.label}`,
            body: `${Math.round(ms.value)} min cook timer reached.`,
            triggeredAtMs: nowMs,
          })
        }
      } else if (ms.kind === 'repeat_minutes' && ms.value >= 1) {
        const step = Math.floor(elapsedMin / ms.value)
        if (step >= 1) {
          if (isFirstPass) {
            for (let s = 1; s <= step; s++) tracker.firedKeys.add(`milestone:${probe.id}:${probe.prediction_started_at}:${ms.id}:${s}`)
          } else {
            const key = `milestone:${probe.id}:${probe.prediction_started_at}:${ms.id}:${step}`
            if (!tracker.firedKeys.has(key)) {
              tracker.firedKeys.add(key)
              events.push({
                id: key,
                kind: 'milestone_reached',
                probeId: probe.id,
                probeName: probe.name,
                title: `${probe.name} · ${ms.label}`,
                body: `Every ${Math.round(ms.value)}m reminder (${Math.round(elapsedMin)}m elapsed).`,
                triggeredAtMs: nowMs,
              })
            }
          }
        }
      }
    }
  }
  return events
}

let sharedAudioCtx: AudioContext | null = null

function getAudioContext(): AudioContext | null {
  if (typeof window === 'undefined') return null
  const Ctor = window.AudioContext
    || (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext
  if (!Ctor) return null
  if (!sharedAudioCtx) {
    sharedAudioCtx = new Ctor()
  }
  return sharedAudioCtx
}

export async function unlockAndRequestAlertPermissions(): Promise<void> {
  try {
    const ctx = getAudioContext()
    if (ctx && ctx.state === 'suspended') {
      await ctx.resume()
    }
  } catch {
    // Audio unlock best-effort
  }
  try {
    if (typeof window !== 'undefined' && 'Notification' in window && Notification.permission === 'default') {
      await Notification.requestPermission()
    }
  } catch {
    // Notification permission best-effort
  }
}

export function playAlertChime(kind: CookAlertKind): void {
  try {
    const ctx = getAudioContext()
    if (!ctx) return
    if (ctx.state === 'suspended') {
      void ctx.resume()
    }
    const notes: { freq: number; offset: number; dur: number; gain: number }[] =
      kind === 'probe_overheat' || kind === 'ambient_high'
        ? [
          { freq: 880, offset: 0, dur: 0.14, gain: 0.22 },
          { freq: 660, offset: 0.16, dur: 0.14, gain: 0.22 },
          { freq: 880, offset: 0.32, dur: 0.18, gain: 0.24 },
        ]
        : kind === 'target_reached'
          ? [
            { freq: 523.25, offset: 0, dur: 0.16, gain: 0.18 },
            { freq: 659.25, offset: 0.15, dur: 0.16, gain: 0.18 },
            { freq: 783.99, offset: 0.3, dur: 0.18, gain: 0.2 },
            { freq: 1046.5, offset: 0.48, dur: 0.34, gain: 0.22 },
          ]
          : kind === 'heads_up' || kind === 'milestone_reached'
            ? [
              { freq: 523.25, offset: 0, dur: 0.18, gain: 0.14 },
              { freq: 659.25, offset: 0.2, dur: 0.26, gain: 0.16 },
            ]
            : [
              { freq: 349.23, offset: 0, dur: 0.22, gain: 0.16 },
              { freq: 261.63, offset: 0.25, dur: 0.32, gain: 0.18 },
            ]

    const baseTime = ctx.currentTime + 0.02
    for (const note of notes) {
      const osc = ctx.createOscillator()
      const gainNode = ctx.createGain()
      osc.type = kind === 'probe_offline' ? 'triangle' : 'sine'
      osc.frequency.setValueAtTime(note.freq, baseTime + note.offset)
      gainNode.gain.setValueAtTime(0.0001, baseTime + note.offset)
      gainNode.gain.exponentialRampToValueAtTime(note.gain, baseTime + note.offset + 0.02)
      gainNode.gain.exponentialRampToValueAtTime(0.0001, baseTime + note.offset + note.dur)
      osc.connect(gainNode)
      gainNode.connect(ctx.destination)
      osc.start(baseTime + note.offset)
      osc.stop(baseTime + note.offset + note.dur + 0.02)
    }
  } catch {
    // Ignore audio errors on restricted environments
  }
}

export function dispatchBrowserNotification(event: CookAlertEvent): void {
  try {
    if (typeof window !== 'undefined' && 'Notification' in window && Notification.permission === 'granted') {
      new Notification(`ThermIQ · ${event.title}`, {
        body: event.body,
        tag: event.id,
      })
    }
  } catch {
    // Ignore Notification constructor errors (e.g. mobile service-worker-only environments)
  }
}

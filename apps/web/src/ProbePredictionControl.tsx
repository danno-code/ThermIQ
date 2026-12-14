import { useEffect, useState, type FormEvent } from 'react'
import { FOOD_CATEGORIES, FOOD_PROFILES, getFoodProfile, type FoodTypeId } from './foodProfiles.ts'
import {
  celsiusToDisplay, displayThicknessToMm, displayToCelsius,
  formatPredictionSummary, formatThicknessEstimate, mmToDisplayThickness,
  type ProbePrediction, type ShaftSensorStatus,
} from './prediction.ts'
import type { ProbeInfo, Unit } from './telemetry.ts'

export type ProbePredictionPayload = {
  food_type?: string | null
  target_temp_c?: number | null
  target_ambient_c?: number | null
  known_thickness_mm?: number | null
  started_at?: string | null
  start_now?: boolean
}

function formatTempInput(tempC: number | null | undefined, unit: Unit): string {
  if (tempC == null || !Number.isFinite(tempC)) return ''
  return String(celsiusToDisplay(tempC, unit))
}

function formatThicknessInput(mm: number | null | undefined, unit: Unit): string {
  if (mm == null || !Number.isFinite(mm)) return ''
  return String(mmToDisplayThickness(mm, unit))
}

function formatShaftTooltip(sensors: ShaftSensorStatus[], unit: Unit): string {
  const parts = sensors.map((s) => {
    const label = s.index === 0 ? 'S1 (tip)' : s.index === 3 ? 'S4 (outer)' : `S${s.index + 1}`
    if (s.tempC === null || s.zone === 'missing') return `${label}: unavailable`
    const temp = `${celsiusToDisplay(s.tempC, unit)}°${unit}`
    const zoneText = s.zone === 'submerged'
      ? 'in food'
      : s.zone === 'exposed'
        ? 'near surface/air'
        : 'ready'
    return `${label}: ${temp} (${zoneText})`
  })
  return `Probe shaft sensors (tip → handle): ${parts.join(' · ')}`
}

export default function ProbePredictionControl({
  probe,
  unit,
  readOnly,
  prediction,
  onUpdate,
}: {
  probe: ProbeInfo
  unit: Unit
  readOnly: boolean
  prediction?: ProbePrediction
  onUpdate: (probeId: string, payload: ProbePredictionPayload) => Promise<void>
}) {
  const activeProfile = getFoodProfile(probe.food_type)
  const [targetDraft, setTargetDraft] = useState(() => formatTempInput(probe.target_temp_c, unit))
  const [editingTarget, setEditingTarget] = useState(false)
  const [cookerDraft, setCookerDraft] = useState(() => formatTempInput(probe.target_ambient_c, unit))
  const [editingCooker, setEditingCooker] = useState(false)
  const [thicknessDraft, setThicknessDraft] = useState(() => formatThicknessInput(probe.known_thickness_mm, unit))
  const [editingThickness, setEditingThickness] = useState(false)
  const [dismissedDetectedMs, setDismissedDetectedMs] = useState<number | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  useEffect(() => {
    if (!editingTarget) {
      setTargetDraft(formatTempInput(probe.target_temp_c, unit))
    }
  }, [editingTarget, probe.target_temp_c, unit])

  useEffect(() => {
    if (!editingCooker) {
      setCookerDraft(formatTempInput(probe.target_ambient_c, unit))
    }
  }, [editingCooker, probe.target_ambient_c, unit])

  useEffect(() => {
    if (!editingThickness) {
      setThicknessDraft(formatThicknessInput(probe.known_thickness_mm, unit))
    }
  }, [editingThickness, probe.known_thickness_mm, unit])

  async function handleFoodChange(nextFoodId: FoodTypeId) {
    const nextProfile = getFoodProfile(nextFoodId)
    const payload: ProbePredictionPayload = { food_type: nextFoodId }
    if (nextProfile.defaultTargetC !== null) {
      payload.target_temp_c = nextProfile.defaultTargetC
      setTargetDraft(formatTempInput(nextProfile.defaultTargetC, unit))
    }
    setBusy(true)
    setError('')
    try {
      await onUpdate(probe.id, payload)
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not save food type.')
      setTargetDraft(formatTempInput(probe.target_temp_c, unit))
    } finally {
      setBusy(false)
    }
  }

  async function commitTempField(
    rawText: string,
    field: 'target_temp_c' | 'target_ambient_c',
    currentValue: number | null | undefined,
    resetDraft: () => void,
  ) {
    const trimmed = rawText.trim()
    const nextC = trimmed === '' ? null : displayToCelsius(Number(trimmed), unit)
    if (trimmed !== '' && (nextC === null || !Number.isFinite(nextC) || nextC < -100 || nextC > 1000)) {
      setError(
        field === 'target_temp_c'
          ? 'Enter a valid target temperature or leave blank for N/A.'
          : 'Enter a valid cooker temperature or leave blank for Auto.',
      )
      return
    }
    const existingC = currentValue ?? null
    if (nextC === existingC || (nextC !== null && existingC !== null && Math.abs(nextC - existingC) < 0.05)) {
      setError('')
      return
    }
    setBusy(true)
    setError('')
    try {
      await onUpdate(probe.id, { [field]: nextC })
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not save temperature.')
      resetDraft()
    } finally {
      setBusy(false)
    }
  }

  async function commitThicknessField(rawText: string) {
    const trimmed = rawText.trim()
    const nextMm = trimmed === '' ? null : displayThicknessToMm(Number(trimmed), unit)
    if (trimmed !== '' && (nextMm === null || !Number.isFinite(nextMm) || nextMm < 5 || nextMm > 300)) {
      setError(
        unit === 'F'
          ? 'Enter thickness between 0.2" and 11.8", or leave blank for Auto.'
          : 'Enter thickness between 5 mm and 300 mm, or leave blank for Auto.',
      )
      return
    }
    const existingMm = probe.known_thickness_mm ?? null
    if (nextMm === existingMm || (nextMm !== null && existingMm !== null && Math.abs(nextMm - existingMm) < 0.1)) {
      setError('')
      return
    }
    setBusy(true)
    setError('')
    try {
      await onUpdate(probe.id, { known_thickness_mm: nextMm })
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not save thickness.')
      setThicknessDraft(formatThicknessInput(probe.known_thickness_mm, unit))
    } finally {
      setBusy(false)
    }
  }

  async function handleTargetSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setEditingTarget(false)
    await commitTempField(targetDraft, 'target_temp_c', probe.target_temp_c, () => {
      setTargetDraft(formatTempInput(probe.target_temp_c, unit))
    })
  }

  async function handleCookerSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setEditingCooker(false)
    await commitTempField(cookerDraft, 'target_ambient_c', probe.target_ambient_c, () => {
      setCookerDraft(formatTempInput(probe.target_ambient_c, unit))
    })
  }

  async function handleThicknessSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setEditingThickness(false)
    await commitThicknessField(thicknessDraft)
  }

  async function handleClearTarget() {
    setTargetDraft('')
    setEditingTarget(false)
    await commitTempField('', 'target_temp_c', probe.target_temp_c, () => {
      setTargetDraft(formatTempInput(probe.target_temp_c, unit))
    })
  }

  async function handleClearCooker() {
    setCookerDraft('')
    setEditingCooker(false)
    await commitTempField('', 'target_ambient_c', probe.target_ambient_c, () => {
      setCookerDraft(formatTempInput(probe.target_ambient_c, unit))
    })
  }

  async function handleClearThickness() {
    setThicknessDraft('')
    setEditingThickness(false)
    await commitThicknessField('')
  }

  async function handleHeatStart(mode: 'now' | 'clear' | number) {
    setBusy(true)
    setError('')
    try {
      if (mode === 'now') {
        await onUpdate(probe.id, { start_now: true })
      } else if (mode === 'clear') {
        await onUpdate(probe.id, { started_at: null })
      } else {
        await onUpdate(probe.id, { started_at: new Date(mode).toISOString() })
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not update heat start.')
    } finally {
      setBusy(false)
    }
  }

  const hasTarget = probe.target_temp_c != null && Number.isFinite(probe.target_temp_c)
  const hasCooker = probe.target_ambient_c != null && Number.isFinite(probe.target_ambient_c)
  const hasKnownThickness = probe.known_thickness_mm != null && Number.isFinite(probe.known_thickness_mm)
  const thicknessUnitLabel = unit === 'F' ? 'in' : 'mm'
  const startedMs = probe.prediction_started_at ? Date.parse(probe.prediction_started_at) : Number.NaN
  const hasStarted = Number.isFinite(startedMs)
  const startedLabel = hasStarted
    ? new Date(startedMs).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })
    : null

  const detectedHeatMs = !hasStarted && prediction?.detectedHeatStartMs != null
    && dismissedDetectedMs !== prediction.detectedHeatStartMs
    ? prediction.detectedHeatStartMs
    : null
  const detectedHeatLabel = detectedHeatMs !== null
    ? new Date(detectedHeatMs).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })
    : null

  let readout = ''
  if (hasTarget) {
    if (!hasStarted) {
      readout = 'Click "On heat" when placed in heat'
    } else if (prediction) {
      readout = formatPredictionSummary(prediction, unit)
    } else {
      readout = 'Calculating…'
    }
  }

  const readoutClass = prediction?.state === 'estimated'
    ? 'prediction-eta prediction-eta-active'
    : prediction?.state === 'reached' || prediction?.state === 'resting'
      ? 'prediction-eta prediction-eta-reached'
      : prediction?.state === 'unreachable' || prediction?.state === 'stalled'
        ? 'prediction-eta prediction-eta-warn'
        : 'prediction-eta'

  const shaftSensors = prediction?.shaftSensors ?? []
  const hasActiveShaftGradient = shaftSensors.some((s) => s.zone === 'submerged' || s.zone === 'exposed')
  const submergedCount = shaftSensors.filter((s) => s.zone === 'submerged').length

  const thickness = prediction?.thicknessEstimate ?? null
  const placementWarning = hasStarted ? (prediction?.placementWarning ?? null) : null
  const showThicknessRow = hasStarted
    && prediction?.state !== 'removed'
    && prediction?.state !== 'unavailable'
  const thicknessTooltip = thickness
    ? `Estimated shortest-axis thickness from live heat diffusion (${thickness.confidence} confidence${
      thickness.submergedShaftCount > 0 ? ` · ${thickness.submergedShaftCount}/4 shaft sensors in food` : ''
    })`
    : 'Waiting for core temperature rise to estimate food thickness'

  return (
    <div className="probe-prediction">
      {shaftSensors.length === 4 && (
        <div className="probe-shaft-row" title={formatShaftTooltip(shaftSensors, unit)}>
          <span>Shaft</span>
          <span className="shaft-indicator">
            <span className="shaft-diagram" aria-hidden="true">
              <span className="shaft-tip" />
              {shaftSensors.map((sensor) => (
                <span
                  key={sensor.index}
                  className={`shaft-dot shaft-${sensor.zone}`}
                />
              ))}
              <span className="shaft-handle" />
            </span>
            <span className="shaft-summary">
              {hasActiveShaftGradient ? `${submergedCount}/4 in food` : 'tip → S4'}
            </span>
          </span>
        </div>
      )}

      <label className="probe-target-label">
        <span>Food</span>
        {readOnly ? (
          <strong className="probe-target-readonly">{activeProfile.label}</strong>
        ) : (
          <select
            className="probe-food-select"
            aria-label={`${probe.name} food type`}
            value={activeProfile.id}
            disabled={busy}
            onChange={(event) => void handleFoodChange(event.target.value as FoodTypeId)}
          >
            {FOOD_CATEGORIES.map((category) => {
              const items = FOOD_PROFILES.filter((p) => p.category === category)
              if (category === 'General') {
                return items.map((item) => (
                  <option key={item.id} value={item.id}>{item.label}</option>
                ))
              }
              return (
                <optgroup key={category} label={category}>
                  {items.map((item) => (
                    <option key={item.id} value={item.id}>{item.label}</option>
                  ))}
                </optgroup>
              )
            })}
          </select>
        )}
      </label>

      <form className="probe-target-row" onSubmit={(event) => void handleTargetSubmit(event)}>
        <label className="probe-target-label">
          <span>Target (°{unit})</span>
          {readOnly ? (
            <strong className="probe-target-readonly">
              {hasTarget ? `${celsiusToDisplay(probe.target_temp_c!, unit)}°${unit}` : 'N/A'}
            </strong>
          ) : (
            <span className="probe-target-input-group">
              <input
                type="number"
                inputMode="decimal"
                step="0.5"
                placeholder="N/A"
                aria-label={`${probe.name} target temperature (°${unit})`}
                value={targetDraft}
                disabled={busy}
                onFocus={() => setEditingTarget(true)}
                onChange={(event) => setTargetDraft(event.target.value)}
                onBlur={() => {
                  setEditingTarget(false)
                  void commitTempField(targetDraft, 'target_temp_c', probe.target_temp_c, () => {
                    setTargetDraft(formatTempInput(probe.target_temp_c, unit))
                  })
                }}
              />
              {(hasTarget || targetDraft.trim() !== '') && (
                <button
                  type="button"
                  className="compact-btn"
                  aria-label={`Set ${probe.name} target to N/A`}
                  title="Clear target (N/A)"
                  disabled={busy}
                  onMouseDown={(event) => event.preventDefault()}
                  onClick={() => void handleClearTarget()}
                >
                  N/A
                </button>
              )}
            </span>
          )}
        </label>
      </form>

      <form className="probe-target-row" onSubmit={(event) => void handleCookerSubmit(event)}>
        <label className="probe-target-label">
          <span>Cooker (°{unit})</span>
          {readOnly ? (
            <strong className="probe-target-readonly">
              {hasCooker ? `${celsiusToDisplay(probe.target_ambient_c!, unit)}°${unit}` : 'Auto'}
            </strong>
          ) : (
            <span className="probe-target-input-group">
              <input
                type="number"
                inputMode="decimal"
                step="1"
                placeholder="Auto"
                aria-label={`${probe.name} target cooker ambient temperature (°${unit})`}
                title="Optional cooker/oven setpoint; probe ambient takes over once stabilized"
                value={cookerDraft}
                disabled={busy}
                onFocus={() => setEditingCooker(true)}
                onChange={(event) => setCookerDraft(event.target.value)}
                onBlur={() => {
                  setEditingCooker(false)
                  void commitTempField(cookerDraft, 'target_ambient_c', probe.target_ambient_c, () => {
                    setCookerDraft(formatTempInput(probe.target_ambient_c, unit))
                  })
                }}
              />
              {(hasCooker || cookerDraft.trim() !== '') && (
                <button
                  type="button"
                  className="compact-btn"
                  aria-label={`Reset ${probe.name} cooker ambient to Auto`}
                  title="Clear cooker setpoint (Auto)"
                  disabled={busy}
                  onMouseDown={(event) => event.preventDefault()}
                  onClick={() => void handleClearCooker()}
                >
                  Auto
                </button>
              )}
            </span>
          )}
        </label>
      </form>

      <form className="probe-target-row" onSubmit={(event) => void handleThicknessSubmit(event)}>
        <label className="probe-target-label">
          <span>Thickness ({thicknessUnitLabel})</span>
          {readOnly ? (
            <strong className="probe-target-readonly">
              {hasKnownThickness
                ? `${mmToDisplayThickness(probe.known_thickness_mm!, unit)} ${thicknessUnitLabel}`
                : 'Auto'}
            </strong>
          ) : (
            <span className="probe-target-input-group">
              <input
                type="number"
                inputMode="decimal"
                step={unit === 'F' ? '0.05' : '1'}
                placeholder="Auto"
                aria-label={`${probe.name} measured thickness (${thicknessUnitLabel})`}
                title="Optional pre-cook shortest-axis thickness; anchors early ETA and checks vertical centering"
                value={thicknessDraft}
                disabled={busy}
                onFocus={() => setEditingThickness(true)}
                onChange={(event) => setThicknessDraft(event.target.value)}
                onBlur={() => {
                  setEditingThickness(false)
                  void commitThicknessField(thicknessDraft)
                }}
              />
              {(hasKnownThickness || thicknessDraft.trim() !== '') && (
                <button
                  type="button"
                  className="compact-btn"
                  aria-label={`Reset ${probe.name} thickness to Auto`}
                  title="Clear entered thickness (Auto)"
                  disabled={busy}
                  onMouseDown={(event) => event.preventDefault()}
                  onClick={() => void handleClearThickness()}
                >
                  Auto
                </button>
              )}
            </span>
          )}
        </label>
      </form>

      {detectedHeatMs !== null && !readOnly && (
        <div className="heat-detected-box" role="status">
          <span>Heat detected ~{detectedHeatLabel}</span>
          <div className="probe-heat-actions">
            <button
              type="button"
              className="compact-btn heat-start-btn"
              disabled={busy}
              title={`Backdate heat start to ${detectedHeatLabel}`}
              onClick={() => void handleHeatStart(detectedHeatMs)}
            >
              Use {detectedHeatLabel}
            </button>
            <button
              type="button"
              className="compact-btn"
              disabled={busy}
              aria-label="Dismiss detected heat start"
              title="Dismiss suggestion"
              onClick={() => setDismissedDetectedMs(detectedHeatMs)}
            >
              ×
            </button>
          </div>
        </div>
      )}

      <div className="probe-heat-row">
        {hasStarted ? (
          <>
            <span className="probe-heat-status">On heat · {startedLabel}</span>
            {!readOnly && (
              <div className="probe-heat-actions">
                <button
                  type="button"
                  className="compact-btn"
                  title="Restart heat start time from now"
                  disabled={busy}
                  onClick={() => void handleHeatStart('now')}
                >
                  Restart
                </button>
                <button
                  type="button"
                  className="compact-btn"
                  title="Clear heat start time"
                  disabled={busy}
                  onClick={() => void handleHeatStart('clear')}
                >
                  Clear
                </button>
              </div>
            )}
          </>
        ) : !readOnly ? (
          <button
            type="button"
            className="compact-btn heat-start-btn"
            title="Mark when food is placed on/in heat"
            disabled={busy}
            onClick={() => void handleHeatStart('now')}
          >
            On heat
          </button>
        ) : (
          <span className="probe-heat-status">Not on heat</span>
        )}
      </div>

      {placementWarning && (
        <p className="probe-placement-warning" role="status" title={placementWarning.detail}>
          <span aria-hidden="true">⚠ </span>
          {placementWarning.message}
        </p>
      )}

      {showThicknessRow && (
        <div className="probe-thickness-row" title={thicknessTooltip}>
          <span>Est. thickness</span>
          {thickness ? (
            <strong className={`probe-thickness-value confidence-${thickness.confidence}`}>
              {formatThicknessEstimate(thickness, unit)}
              {thickness.confidence === 'low' ? ' · early' : ''}
            </strong>
          ) : (
            <span className="probe-thickness-pending">Warming up…</span>
          )}
        </div>
      )}

      {hasTarget && (
        <p className={readoutClass} role="status">
          {prediction?.state === 'estimated' ? `ETA ${readout}` : readout}
        </p>
      )}
      {error && <p className="probe-prediction-error" role="alert">{error}</p>}
    </div>
  )
}

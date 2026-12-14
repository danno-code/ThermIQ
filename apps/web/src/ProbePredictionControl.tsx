import { useEffect, useState, type FormEvent } from 'react'
import { FOOD_CATEGORIES, FOOD_PROFILES, getFoodProfile, type FoodTypeId } from './foodProfiles.ts'
import {
  celsiusToDisplay, displayToCelsius, formatPredictionSummary, formatThicknessEstimate,
  type ProbePrediction,
} from './prediction.ts'
import type { ProbeInfo, Unit } from './telemetry.ts'

export type ProbePredictionPayload = {
  food_type?: string | null
  target_temp_c?: number | null
  target_ambient_c?: number | null
  started_at?: string | null
  start_now?: boolean
}

function formatTempInput(tempC: number | null | undefined, unit: Unit): string {
  if (tempC == null || !Number.isFinite(tempC)) return ''
  return String(celsiusToDisplay(tempC, unit))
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

  async function handleFoodChange(nextFoodId: FoodTypeId) {
    const nextProfile = getFoodProfile(nextFoodId)
    const payload: ProbePredictionPayload = { food_type: nextFoodId }
    // Auto-fill target temperature from food profile (user can still override freely afterward).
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

  async function handleHeatStart(startNow: boolean) {
    setBusy(true)
    setError('')
    try {
      await onUpdate(probe.id, startNow ? { start_now: true } : { started_at: null })
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not update heat start.')
    } finally {
      setBusy(false)
    }
  }

  const hasTarget = probe.target_temp_c != null && Number.isFinite(probe.target_temp_c)
  const hasCooker = probe.target_ambient_c != null && Number.isFinite(probe.target_ambient_c)
  const startedMs = probe.prediction_started_at ? Date.parse(probe.prediction_started_at) : Number.NaN
  const hasStarted = Number.isFinite(startedMs)
  const startedLabel = hasStarted
    ? new Date(startedMs).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })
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
                  onClick={() => void handleHeatStart(true)}
                >
                  Restart
                </button>
                <button
                  type="button"
                  className="compact-btn"
                  title="Clear heat start time"
                  disabled={busy}
                  onClick={() => void handleHeatStart(false)}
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
            onClick={() => void handleHeatStart(true)}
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

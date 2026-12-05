import { useEffect, useState, type FormEvent } from 'react'
import {
  celsiusToDisplay, displayToCelsius, formatPredictionSummary,
  type ProbePrediction,
} from './prediction.ts'
import type { ProbeInfo, Unit } from './telemetry.ts'

function formatTargetInput(targetC: number | null | undefined, unit: Unit): string {
  if (targetC == null || !Number.isFinite(targetC)) return ''
  return String(celsiusToDisplay(targetC, unit))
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
  onUpdate: (probeId: string, payload: { target_temp_c?: number | null; started_at?: string | null; start_now?: boolean }) => Promise<void>
}) {
  const [draft, setDraft] = useState(() => formatTargetInput(probe.target_temp_c, unit))
  const [editing, setEditing] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  useEffect(() => {
    if (!editing) {
      setDraft(formatTargetInput(probe.target_temp_c, unit))
    }
  }, [editing, probe.target_temp_c, unit])

  async function commitTarget(rawText: string) {
    const trimmed = rawText.trim()
    const nextC = trimmed === '' ? null : displayToCelsius(Number(trimmed), unit)
    if (trimmed !== '' && (nextC === null || !Number.isFinite(nextC) || nextC < -100 || nextC > 1000)) {
      setError('Enter a valid temperature or leave blank for N/A.')
      return
    }
    const currentC = probe.target_temp_c ?? null
    if (nextC === currentC || (nextC !== null && currentC !== null && Math.abs(nextC - currentC) < 0.05)) {
      setError('')
      return
    }
    setBusy(true)
    setError('')
    try {
      await onUpdate(probe.id, { target_temp_c: nextC })
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not save target.')
      setDraft(formatTargetInput(probe.target_temp_c, unit))
    } finally {
      setBusy(false)
    }
  }

  async function handleSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setEditing(false)
    await commitTarget(draft)
  }

  async function handleClearTarget() {
    setDraft('')
    setEditing(false)
    await commitTarget('')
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

  return (
    <div className="probe-prediction">
      <form className="probe-target-row" onSubmit={(event) => void handleSubmit(event)}>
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
                value={draft}
                disabled={busy}
                onFocus={() => setEditing(true)}
                onChange={(event) => setDraft(event.target.value)}
                onBlur={() => {
                  setEditing(false)
                  void commitTarget(draft)
                }}
              />
              {(hasTarget || draft.trim() !== '') && (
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

      {hasTarget && (
        <p className={readoutClass} role="status">
          {prediction?.state === 'estimated' ? `ETA ${readout}` : readout}
        </p>
      )}
      {error && <p className="probe-prediction-error" role="alert">{error}</p>}
    </div>
  )
}

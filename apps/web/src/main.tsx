import { lazy, Suspense, useCallback, useEffect, useRef, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { batteryStatus, formatTemperature, type Reading, type Snapshot, type Unit } from './telemetry.ts'
import { recordSnapshot, type HistoryWindowId } from './history.ts'
import {
  createCookAlertTracker, dispatchBrowserNotification, evaluateCookAlerts, evaluateExtraCookAlerts,
  playAlertChime, unlockAndRequestAlertPermissions, type CookAlertEvent,
} from './alerts.ts'
import {
  buildRadialCrossSection, computeCarryoverAdvice, computePasteurizationProgress,
  detectEvaporativeStall, evaluateProbeHandleHeat, extractCoreSamplesForProbe,
  type ProbeCookInsights,
} from './cookIntelligence.ts'
import type { ProbePrediction } from './prediction.ts'
import BluetoothScan from './BluetoothScan.tsx'
import PartyBoard, { PartyQrModal } from './PartyBoard.tsx'
import ProbeCrossSection from './ProbeCrossSection.tsx'
import ProbePredictionControl, { type ProbePredictionPayload } from './ProbePredictionControl.tsx'
import ProbeSensorModal from './ProbeSensorModal.tsx'
import ProbeSettings from './ProbeSettings.tsx'
import PublicCook from './PublicCook.tsx'
import CookSessions from './CookSessions.tsx'
import EquipmentEditor from './EquipmentEditor.tsx'
import { equipmentRequest, type Profile } from './equipment.ts'
import './styles.css'

const TemperatureChart = lazy(() => import('./TemperatureChart.tsx'))

type DashboardState =
  | { status: 'loading' }
  | { status: 'ready'; snapshot: Snapshot }
  | { status: 'error'; message: string }

function temperature(reading: Reading | undefined, unit: Unit) {
  return formatTemperature(reading?.quality === 'valid' ? reading.temperature_c : null, unit)
}

function BatteryIcon({ percent }: { percent: number | null }) {
  const fillWidth = percent == null ? 0 : Math.max(1, Math.round(percent / 100 * 12))
  return (
    <svg width="18" height="11" viewBox="0 0 18 11" aria-hidden="true">
      <rect x="0.75" y="0.75" width="14.5" height="9.5" rx="2" fill="none" stroke="currentColor" strokeWidth="1.3" />
      <rect x="16" y="3.2" width="1.8" height="4.6" rx="0.8" fill="currentColor" />
      {fillWidth > 0 && <rect x="2" y="2" width={fillWidth} height="7" rx="1" fill="currentColor" />}
    </svg>
  )
}

function App() {
  const [state, setState] = useState<DashboardState>({ status: 'loading' })
  const [access, setAccess] = useState<"loading" | "owner" | "viewer" | "error">("loading")
  const [directBluetooth, setDirectBluetooth] = useState(false)
  const [unit, setUnit] = useState<Unit>('F')
  const [history, setHistory] = useState<Snapshot[]>([])
  const [profiles, setProfiles] = useState<Profile[]>([])
  const [profileError, setProfileError] = useState('')
  const [predictions, setPredictions] = useState<Record<string, ProbePrediction>>({})
  const [alertsEnabled, setAlertsEnabled] = useState<boolean>(() => {
    try {
      return window.localStorage.getItem('thermiq.alertsEnabled') === '1'
    } catch {
      return false
    }
  })
  const [eyeChartModesEnabled, setEyeChartModesEnabled] = useState<boolean>(() => {
    try {
      return window.localStorage.getItem('thermiq.eyeChartModesEnabled') === '1'
    } catch {
      return false
    }
  })
  const [activeSensorPlotProbeId, setActiveSensorPlotProbeId] = useState<string | null>(null)
  const [chartWindowId, setChartWindowId] = useState<HistoryWindowId>('10m')
  const [activeAlerts, setActiveAlerts] = useState<CookAlertEvent[]>([])
  const [partyMode, setPartyMode] = useState<boolean>(() => {
    try {
      return new URLSearchParams(window.location.search).get('view') === 'party'
    } catch {
      return false
    }
  })
  const [showPartyShare, setShowPartyShare] = useState(false)
  const [tabletMode, setTabletMode] = useState(false)
  const alertTrackerRef = useRef(createCookAlertTracker())

  useEffect(() => {
    if (!tabletMode || typeof navigator === 'undefined' || !('wakeLock' in navigator)) return
    let sentinel: { release: () => Promise<void> } | null = null
    let cancelled = false
    const acquire = async () => {
      try {
        const wl = await (navigator as unknown as { wakeLock: { request: (t: string) => Promise<{ release: () => Promise<void> }> } }).wakeLock.request('screen')
        if (cancelled) await wl.release()
        else sentinel = wl
      } catch {
        // Wake lock unsupported or denied in this context
      }
    }
    void acquire()
    const onVis = () => {
      if (document.visibilityState === 'visible') void acquire()
    }
    document.addEventListener('visibilitychange', onVis)
    return () => {
      cancelled = true
      document.removeEventListener('visibilitychange', onVis)
      void sentinel?.release()
    }
  }, [tabletMode])

  const handlePredictionsChange = useCallback((next: Record<string, ProbePrediction>) => {
    setPredictions(next)
  }, [])

  useEffect(() => {
    if (!alertsEnabled) return
    const list = Object.values(predictions)
    const now = Date.now()
    const predEvents = list.length > 0 ? evaluateCookAlerts(list, alertTrackerRef.current, now, unit) : []
    const extraEvents = state.status === 'ready'
      ? evaluateExtraCookAlerts(state.snapshot, alertTrackerRef.current, now, unit)
      : []
    const fired = [...predEvents, ...extraEvents]
    if (fired.length === 0) return
    const priorityOrder = ['probe_overheat', 'ambient_high', 'target_reached', 'ambient_low', 'probe_offline', 'heads_up', 'milestone_reached'] as const
    const topKind = priorityOrder.find((k) => fired.some((e) => e.kind === k)) ?? fired[0].kind
    playAlertChime(topKind)
    for (const evt of fired) {
      dispatchBrowserNotification(evt)
    }
    setActiveAlerts((prev) => [...fired, ...prev.filter((p) => !fired.some((f) => f.id === p.id))].slice(0, 6))
  }, [alertsEnabled, predictions, state, unit])

  function toggleAlerts() {
    const next = !alertsEnabled
    setAlertsEnabled(next)
    try {
      window.localStorage.setItem('thermiq.alertsEnabled', next ? '1' : '0')
    } catch {
      // Ignore storage failures
    }
    if (next) {
      alertTrackerRef.current = createCookAlertTracker()
      void unlockAndRequestAlertPermissions()
    }
  }

  function toggleEyeChartModes() {
    const next = !eyeChartModesEnabled
    setEyeChartModesEnabled(next)
    try {
      window.localStorage.setItem('thermiq.eyeChartModesEnabled', next ? '1' : '0')
    } catch {
      // Ignore storage failures
    }
  }

  function applyProbePredictionState(
    updates: {
      probe_id: string
      food_type?: string | null
      target_temp_c: number | null
      target_ambient_c?: number | null
      known_thickness_mm?: number | null
      started_at: string | null
      resting_started_at?: string | null
    }[],
  ) {
    const byId = new Map(updates.map((item) => [item.probe_id, item]))
    const patchProbes = (list: Snapshot['probes']) => list.map((probe) => {
      const updated = byId.get(probe.id)
      return updated
        ? {
          ...probe,
          food_type: updated.food_type ?? null,
          target_temp_c: updated.target_temp_c,
          target_ambient_c: updated.target_ambient_c ?? null,
          known_thickness_mm: updated.known_thickness_mm ?? null,
          prediction_started_at: updated.started_at,
          resting_started_at: updated.resting_started_at ?? null,
        }
        : probe
    })
    setState((current) => (
      current.status === 'ready'
        ? { ...current, snapshot: { ...current.snapshot, probes: patchProbes(current.snapshot.probes) } }
        : current
    ))
    setHistory((current) => {
      const last = current.at(-1)
      if (!last) return current
      return [...current.slice(0, -1), { ...last, probes: patchProbes(last.probes) }]
    })
  }

  async function updateProbePrediction(
    probeId: string,
    payload: ProbePredictionPayload,
  ) {
    const response = await fetch(`/api/v1/probes/${encodeURIComponent(probeId)}/prediction`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    })
    const body = await response.json().catch(() => ({}))
    if (!response.ok) {
      throw new Error(typeof body.detail === 'string' ? body.detail : 'Could not update probe prediction.')
    }
    applyProbePredictionState([body])
  }

  async function updateAllProbesCookerTemp(targetAmbientC: number | null) {
    const probes = state.status === 'ready' ? state.snapshot.probes : []
    if (probes.length === 0) return
    const results = await Promise.all(probes.map(async (p) => {
      const response = await fetch(`/api/v1/probes/${encodeURIComponent(p.id)}/prediction`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ target_ambient_c: targetAmbientC }),
      })
      const body = await response.json().catch(() => ({}))
      if (!response.ok) {
        throw new Error(typeof body.detail === 'string' ? body.detail : 'Could not update cooker temperature.')
      }
      return body
    }))
    applyProbePredictionState(results)
  }

  async function startAllOnHeat() {
    const ids = (state.status === 'ready' ? state.snapshot.probes : []).map((p) => p.id)
    if (ids.length === 0) return
    const response = await fetch('/api/v1/probes/predictions/start', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ probe_ids: ids }),
    })
    const body = await response.json().catch(() => [])
    if (response.ok && Array.isArray(body)) {
      applyProbePredictionState(body)
    }
  }

  useEffect(() => {
    const controller = new AbortController()
    fetch('/api/access', { signal: controller.signal, cache: 'no-store' })
      .then(async (response) => {
        if (!response.ok) throw new Error('Access check failed')
        const result = await response.json()
        if (typeof result.read_only !== 'boolean') throw new Error('Invalid access response')
        if (!controller.signal.aborted) setAccess(result.read_only ? 'viewer' : 'owner')
      })
      .catch(() => { if (!controller.signal.aborted) setAccess('error') })
    return () => controller.abort()
  }, [])

  useEffect(() => {
    if (access !== 'owner') return
    const controller = new AbortController()
    fetch('/api/health', { signal: controller.signal })
      .then((response) => response.ok ? response.json() : null)
      .then((health) => { if (health?.telemetry_source === 'ble_direct') setDirectBluetooth(true) })
      .catch(() => {})
    equipmentRequest<Profile[]>('', { signal: controller.signal })
      .then((loaded) => setProfiles((current) => [
        ...current, ...loaded.filter((profile) => !current.some((item) => item.id === profile.id)),
      ]))
      .catch(() => {
        if (!controller.signal.aborted) setProfileError('Could not load saved equipment profiles.')
      })
    return () => controller.abort()
  }, [access])

  useEffect(() => {
    let stopped = false
    let nextPoll: number
    let request: AbortController

    async function poll() {
      request = new AbortController()
      try {
        const response = await fetch('/api/v1/telemetry', {
          cache: 'no-store',
          signal: AbortSignal.any([request.signal, AbortSignal.timeout(5000)]),
        })
        if (!response.ok) {
          const body = await response.json().catch(() => undefined)
          throw new Error(typeof body?.detail === 'string' ? body.detail : 'Temperature feed unavailable.')
        }
        const snapshot: Snapshot = await response.json()
        if (!stopped) {
          setState({ status: 'ready', snapshot })
          setHistory((previous) => recordSnapshot(previous, snapshot))
        }
      } catch (error) {
        if (!stopped) setState({
          status: 'error',
          message: error instanceof Error && error.name === 'Error'
            ? error.message
            : 'Could not reach the temperature feed.',
        })
      } finally {
        if (!stopped) nextPoll = window.setTimeout(poll, 2000)
      }
    }

    void poll()
    return () => {
      stopped = true
      window.clearTimeout(nextPoll)
      request?.abort()
    }
  }, [])

  const snapshot = state.status === 'ready' ? state.snapshot : undefined
  const probeNames = snapshot ? Object.fromEntries(snapshot.probes.map((probe) => [probe.id, probe.name])) : undefined
  const source = snapshot?.source === 'simulator' ? 'Simulator'
    : snapshot?.device_id === 'direct-ble' ? 'Direct Bluetooth'
      : snapshot?.active_relay_role === 'travel' ? 'Bluetooth relay · Travel'
        : 'Bluetooth relay'

  const partyShareUrl = typeof window !== 'undefined'
    ? `${window.location.origin}/?view=party`
    : 'http://thermiq.example.net:8081/?view=party'

  return (
    <main className={tabletMode ? 'tablet-mode' : undefined}>
      <header className="topbar">
        <strong>Therm<span>IQ</span></strong>
        <div className="topbar-controls">
          <button
            type="button"
            className="alerts-toggle"
            aria-pressed={partyMode}
            title="Toggle guest-friendly Party Board view"
            onClick={() => setPartyMode((v) => !v)}
          >
            Party
          </button>
          <button
            type="button"
            className="alerts-toggle"
            title="Show scannable QR code for the Party Board"
            onClick={() => setShowPartyShare(true)}
          >
            QR
          </button>
          <button
            type="button"
            className="alerts-toggle"
            aria-pressed={tabletMode}
            title="Enlarge probe readouts and keep the screen awake on kitchen tablets"
            onClick={() => setTabletMode((v) => !v)}
          >
            Tablet {tabletMode ? 'On' : 'Off'}
          </button>
          <button
            type="button"
            className="alerts-toggle"
            aria-pressed={eyeChartModesEnabled}
            title="Enable multi-sensor eye chart plotting across all probes"
            onClick={toggleEyeChartModes}
          >
            Eye chart {eyeChartModesEnabled ? 'On' : 'Off'}
          </button>
          <button
            type="button"
            className="alerts-toggle"
            aria-pressed={alertsEnabled}
            title="Toggle 2-minute heads-up, target reached, and probe offline audio/browser alerts"
            onClick={toggleAlerts}
          >
            <span aria-hidden="true">{alertsEnabled ? '🔔' : '🔕'}</span>{' '}
            Alerts {alertsEnabled ? 'On' : 'Off'}
          </button>
          <fieldset>
            <legend className="sr-only">Temperature unit</legend>
            {(['F', 'C'] as const).map((option) => (
              <button key={option} aria-pressed={unit === option} onClick={() => setUnit(option)}>
                °{option}
              </button>
            ))}
          </fieldset>
        </div>
      </header>
      {activeAlerts.length > 0 && (
        <section className="cook-alerts" aria-label="Active cook alerts">
          {activeAlerts.map((evt) => (
            <div key={evt.id} className={`cook-alert-banner alert-${evt.kind}`} role="alert">
              <div>
                <strong>{evt.title}</strong>
                <span> · {evt.body}</span>
              </div>
              <button
                type="button"
                className="compact-btn"
                aria-label={`Dismiss alert: ${evt.title}`}
                onClick={() => setActiveAlerts((prev) => prev.filter((item) => item.id !== evt.id))}
              >
                Dismiss
              </button>
            </div>
          ))}
        </section>
      )}
      {partyMode ? (
        <PartyBoard
          snapshot={snapshot}
          predictions={predictions}
          unit={unit}
          onExit={() => setPartyMode(false)}
          onOpenShare={() => setShowPartyShare(true)}
        />
      ) : (
        <>
      {access === 'viewer' && <p className="readonly-banner" role="status">
        <span aria-hidden="true">🔒 </span><strong>Read only</strong> · You can view live readings and the active cook.
      </p>}
      {access === 'error' && <p role="alert">Could not verify dashboard access. Editing controls are unavailable.</p>}
      {access === 'owner' && directBluetooth && <BluetoothScan />}
      <section aria-labelledby="dashboard-title">
        <div className="overview">
          <div>
            <h1 id="dashboard-title">Probe dashboard</h1>
            {snapshot && <p>{snapshot.source === 'simulator' ? 'Synthetic readings' : snapshot.device_id}</p>}
          </div>
          {snapshot && <span className="source">{source}</span>}
        </div>

        {state.status === 'loading' && <p role="status">Loading temperature feed…</p>}
        {state.status === 'error' && <p className="error" role="status">{state.message} Retrying automatically.</p>}
        {snapshot && (
          <>
            <div className="probes">
              {snapshot.probes.map((probe) => {
                const readings = snapshot.readings.filter((reading) => reading.probe_id === probe.id)
                const core = readings.find((reading) => reading.sensor_type === 'food_core')
                const ambient = readings.find((reading) => reading.sensor_type === 'ambient')
                const shaft = readings.filter((reading) => reading.sensor_type === 'internal_shaft')
                const soc = readings.find((reading) => reading.sensor_type === 'device_diagnostic')
                const battery = batteryStatus(readings.find((reading) => reading.sensor_type === 'battery'))
                const pred = predictions[probe.id]
                const startedMs = probe.prediction_started_at ? Date.parse(probe.prediction_started_at) : null
                const restingMs = probe.resting_started_at ? Date.parse(probe.resting_started_at) : null
                const isResting = Boolean(probe.resting_started_at) || pred?.state === 'resting'
                const coreVal = core?.quality === 'valid' ? core.temperature_c : null
                const ambVal = ambient?.quality === 'valid' ? ambient.temperature_c : null
                const shaftStatuses = pred?.shaftSensors ?? shaft.map((r, i) => ({
                  index: r.sensor_index ?? i,
                  tempC: r.quality === 'valid' ? r.temperature_c : null,
                  zone: (r.quality !== 'valid' || r.temperature_c == null ? 'missing' : (ambVal != null && Math.abs(ambVal - r.temperature_c) < 12 ? 'exposed' : 'submerged')) as 'missing' | 'exposed' | 'submerged',
                }))
                const coreSamples = extractCoreSamplesForProbe(history, probe.id, Number.isFinite(startedMs) ? startedMs : null)
                const insights: ProbeCookInsights = {
                  handleHeat: evaluateProbeHandleHeat(soc),
                  carryover: startedMs !== null && Number.isFinite(startedMs)
                    ? computeCarryoverAdvice({
                      isResting,
                      coreC: coreVal,
                      targetTempC: probe.target_temp_c ?? null,
                      shaftSensors: shaftStatuses,
                      coreSamples,
                      restingStartedAtMs: restingMs !== null && Number.isFinite(restingMs) ? restingMs : null,
                      knownThicknessMm: probe.known_thickness_mm ?? null,
                      estimatedThicknessMm: pred?.thicknessEstimate?.thicknessMm ?? null,
                    })
                    : null,
                  pasteurization: startedMs !== null && Number.isFinite(startedMs)
                    ? computePasteurizationProgress(probe.food_type, probe.target_temp_c ?? null, coreSamples)
                    : null,
                  stall: detectEvaporativeStall({
                    foodType: probe.food_type,
                    targetTempC: probe.target_temp_c ?? null,
                    isResting,
                    startedAtMs: startedMs !== null && Number.isFinite(startedMs) ? startedMs : null,
                    coreC: coreVal,
                    ambientC: ambVal,
                    coreSamples,
                    predictedRemainingMs: pred?.remainingMs ?? null,
                  }),
                  crossSection: buildRadialCrossSection({
                    coreC: coreVal,
                    shaftSensors: shaftStatuses,
                    ambientC: ambVal,
                    knownThicknessMm: probe.known_thickness_mm ?? null,
                    estimatedThicknessMm: pred?.thicknessEstimate?.thicknessMm ?? null,
                    submergedShaftCount: pred?.submergedShaftCount ?? shaftStatuses.filter((s) => s.zone === 'submerged').length,
                  }),
                }
                return (
                  <article key={probe.id}>
                    <div className="probe-header">
                      <h2>{probe.name}</h2>
                      <div className="probe-header-actions">
                        <button
                          type="button"
                          className="compact-btn"
                          title={`Open multi-sensor plot for ${probe.name}`}
                          onClick={() => setActiveSensorPlotProbeId(probe.id)}
                        >
                          Sensor plot
                        </button>
                        {battery && (
                          <span
                            className={`battery-badge${battery.low ? ' battery-low' : ''}${battery.stale ? ' battery-stale' : ''}`}
                            aria-label={battery.label}
                            title={battery.label}
                          >
                            <BatteryIcon percent={battery.percent} />
                            <span>{battery.text}</span>
                          </span>
                        )}
                      </div>
                    </div>
                    {insights.handleHeat && insights.handleHeat.level !== 'normal' && (
                      <div className={`handle-heat-banner heat-${insights.handleHeat.level}`} role="alert">
                        {insights.handleHeat.level === 'critical'
                          ? `CRITICAL handle temp: ${formatTemperature(insights.handleHeat.tempC, unit)} — pull from flame!`
                          : insights.handleHeat.level === 'warning'
                            ? `Handle hot: ${formatTemperature(insights.handleHeat.tempC, unit)}`
                            : `Handle warm: ${formatTemperature(insights.handleHeat.tempC, unit)}`}
                      </div>
                    )}
                    <dl>
                      <div className="core"><dt>Food core</dt><dd>{temperature(core, unit)}</dd></div>
                      <div><dt>Ambient</dt><dd>{temperature(ambient, unit)}</dd></div>
                      {shaft.map((reading) => (
                        <div key={reading.sensor_id}>
                          <dt>Shaft {reading.sensor_index == null ? '' : reading.sensor_index + 1}</dt>
                          <dd>{temperature(reading, unit)}</dd>
                        </div>
                      ))}
                    </dl>
                    <ProbeCrossSection section={insights.crossSection} unit={unit} />
                    <ProbePredictionControl
                      probe={probe}
                      unit={unit}
                      readOnly={access !== 'owner'}
                      prediction={pred}
                      insights={insights}
                      probeCount={snapshot.probes.length}
                      onUpdate={updateProbePrediction}
                      onUpdateAllCooker={snapshot.probes.length > 1 ? updateAllProbesCookerTemp : undefined}
                    />
                  </article>
                )
              })}
            </div>
            {snapshot.probes.length === 0 && <p>No probes discovered.</p>}
            <p className="timestamp">
              Last sample <time dateTime={snapshot.observed_at}>{new Date(snapshot.observed_at).toLocaleTimeString()}</time>
            </p>
            {access === 'owner' && snapshot.probes.length > 0 && (
              <ProbeSettings probes={snapshot.probes} onSaved={(probes) => setState((current) =>
                current.status === 'ready' ? { ...current, snapshot: { ...current.snapshot, probes } } : current)} />
            )}
          </>
        )}
      </section>
      {history.length > 0 && (
        <Suspense fallback={<p role="status">Loading chart…</p>}>
          <TemperatureChart
            history={history}
            unit={unit}
            readOnly={access !== 'owner'}
            eyeChartModesEnabled={eyeChartModesEnabled}
            onWindowChange={setChartWindowId}
            onPredictionsChange={handlePredictionsChange}
            onStartAllOnHeat={startAllOnHeat}
          />
        </Suspense>
      )}
      {activeSensorPlotProbeId && (() => {
        const activeProbe = snapshot?.probes.find((item) => item.id === activeSensorPlotProbeId)
        if (!activeProbe) return null
        return (
          <ProbeSensorModal
            probe={activeProbe}
            history={history}
            unit={unit}
            initialWindowId={chartWindowId}
            onClose={() => setActiveSensorPlotProbeId(null)}
          />
        )
      })()}
      {access === 'viewer' && <PublicCook snapshot={snapshot} unit={unit} />}
      {access === 'owner' && <>
        <CookSessions unit={unit} profiles={profiles} liveHistory={history} snapshot={snapshot}
          probeIds={snapshot?.probes.map((probe) => probe.id) ?? []} probeNames={probeNames} />
        {profileError && <p role="alert">{profileError}</p>}
        <EquipmentEditor probeIds={snapshot?.probes.map((probe) => probe.id) ?? []} probeNames={probeNames} profiles={profiles}
          onSaved={(profile) => setProfiles((current) => [profile, ...current.filter((item) => item.id !== profile.id)])} />
      </>}
        </>
      )}
      {showPartyShare && (
        <PartyQrModal
          shareUrl={partyShareUrl}
          onClose={() => setShowPartyShare(false)}
        />
      )}
    </main>
  )
}

createRoot(document.getElementById('root')!).render(<App />)

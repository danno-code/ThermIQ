import { useMemo, useState } from 'react'
import { encodeQrCode } from './qrCode.ts'
import type { ProbePrediction } from './prediction.ts'
import { formatTemperature, type Snapshot, type Unit } from './telemetry.ts'

export function QrCodeSvg({ url, size = 188 }: { url: string; size?: number }) {
  const matrix = useMemo(() => {
    try {
      return encodeQrCode(url)
    } catch {
      return null
    }
  }, [url])

  if (!matrix) {
    return <p className="probe-prediction-error">URL too long to render as QR code.</p>
  }
  const quiet = 4
  const total = matrix.size + quiet * 2
  return (
    <svg
      viewBox={`0 0 ${total} ${total}`}
      width={size}
      height={size}
      role="img"
      aria-label={`QR code for ${url}`}
      style={{ background: '#ffffff', borderRadius: 12, display: 'block' }}
    >
      <rect width={total} height={total} fill="#ffffff" />
      {matrix.modules.map((row, r) => row.map((dark, c) => (
        dark ? <rect key={`${r}-${c}`} x={c + quiet} y={r + quiet} width={1} height={1} fill="#111827" /> : null
      )))}
    </svg>
  )
}

export function PartyQrModal({
  shareUrl,
  onClose,
}: {
  shareUrl: string
  onClose: () => void
}) {
  const [copied, setCopied] = useState(false)

  async function copyUrl() {
    try {
      await navigator.clipboard.writeText(shareUrl)
      setCopied(true)
      window.setTimeout(() => setCopied(false), 2000)
    } catch {
      setCopied(false)
    }
  }

  return (
    <div className="modal-backdrop" role="dialog" aria-modal="true" aria-label="Share Party Board" onClick={onClose}>
      <div className="modal-card party-qr-card" onClick={(e) => e.stopPropagation()}>
        <div className="modal-header">
          <h2>Party Board QR Share</h2>
          <button type="button" className="compact-btn" onClick={onClose} aria-label="Close">×</button>
        </div>
        <p>Guests can scan this code to view live read-only meat temperatures and ready times.</p>
        <div className="party-qr-box">
          <QrCodeSvg url={shareUrl} size={210} />
        </div>
        <code className="party-qr-url">{shareUrl}</code>
        <div className="session-controls">
          <button type="button" onClick={() => void copyUrl()}>{copied ? 'Copied!' : 'Copy link'}</button>
          <a href={shareUrl} target="_blank" rel="noreferrer">Open guest view</a>
        </div>
      </div>
    </div>
  )
}

export default function PartyBoard({
  snapshot,
  predictions,
  unit,
  onExit,
  onOpenShare,
}: {
  snapshot?: Snapshot
  predictions: Record<string, ProbePrediction>
  unit: Unit
  onExit: () => void
  onOpenShare: () => void
}) {
  const probes = snapshot?.probes ?? []
  const activeProbes = probes.filter((p) => Boolean(p.prediction_started_at))
  const displayProbes = activeProbes.length > 0 ? activeProbes : probes

  return (
    <section className="party-board" aria-label="Guest Party Board">
      <div className="party-board-header">
        <div>
          <span className="party-pill">LIVE COOKOUT BOARD</span>
          <h1>What&apos;s on the heat</h1>
          {snapshot?.source === 'simulator' && <p className="party-sim-badge">SIMULATOR · Synthetic readings</p>}
        </div>
        <div className="party-board-actions">
          <button type="button" className="compact-btn" onClick={onOpenShare}>Share QR</button>
          <button type="button" className="compact-btn" onClick={onExit}>Full dashboard</button>
        </div>
      </div>

      {!snapshot ? (
        <p role="status">Waiting for live temperatures…</p>
      ) : displayProbes.length === 0 ? (
        <p>No probes active yet. Check back soon!</p>
      ) : (
        <div className="party-grid">
          {displayProbes.map((probe) => {
            const readings = snapshot.readings.filter((r) => r.probe_id === probe.id)
            const core = readings.find((r) => r.sensor_type === 'food_core')
            const pred = predictions[probe.id]
            const isResting = Boolean(probe.resting_started_at)
            const isReached = pred?.state === 'reached' || (
              core?.quality === 'valid' && core.temperature_c != null && probe.target_temp_c != null && core.temperature_c >= probe.target_temp_c
            )
            const statusText = isReached
              ? 'READY!'
              : isResting
                ? 'Resting'
                : pred?.etaMs
                  ? `Ready ~${new Date(pred.etaMs).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })}`
                  : probe.prediction_started_at
                    ? 'Cooking'
                    : 'Standby'
            const target = probe.target_temp_c
            const cur = core?.quality === 'valid' ? core.temperature_c : null
            const pct = (target != null && cur != null)
              ? Math.max(4, Math.min(100, Math.round(((cur - Math.min(cur, 20)) / Math.max(1, target - Math.min(cur, 20))) * 100)))
              : 0

            return (
              <article key={probe.id} className={`party-card${isReached ? ' party-ready' : ''}`}>
                <div className="party-card-top">
                  <h2>{probe.name}</h2>
                  <span className={`party-status${isReached ? ' ready' : isResting ? ' resting' : ''}`}>{statusText}</span>
                </div>
                <div className="party-temp">{formatTemperature(cur, unit)}</div>
                {target != null && (
                  <>
                    <div className="party-progress-track">
                      <div className="party-progress-fill" style={{ width: `${isReached ? 100 : pct}%` }} />
                    </div>
                    <div className="party-target">Target {formatTemperature(target, unit)}</div>
                  </>
                )}
              </article>
            )
          })}
        </div>
      )}
    </section>
  )
}

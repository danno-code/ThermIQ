import { useEffect, useId, useMemo, useRef, useState } from 'react'
import { LineChart, type LineSeriesOption } from 'echarts/charts'
import {
  AriaComponent, GridComponent, LegendComponent, MarkLineComponent, TooltipComponent,
} from 'echarts/components'
import { init, use, type EChartsType } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import {
  HISTORY_WINDOWS, buildProbeSeriesData, computeScrollAnchorMs, formatHistorySpan,
  formatRelativeAxisTick, formatRelativeOffset, mergeHistoryWindow, toRelativeSeriesData,
  type HistoryWindowId,
} from './history.ts'
import {
  PREDICTION_REFIT_INTERVAL_MS, buildAmbientProjectionPoints, celsiusToDisplay,
  computePredictionHistorySeconds, computePredictionWindow, formatPredictionSummary, predictProbe,
  type PredictionWindow, type ProbePrediction,
} from './prediction.ts'
import { PROFILE_DEPTH_SERIES, isProbeOnHeat } from './probeOverlay.ts'
import type { ProbeInfo, Snapshot, Unit } from './telemetry.ts'

use([AriaComponent, GridComponent, LegendComponent, MarkLineComponent, LineChart, TooltipComponent, CanvasRenderer])

type PopoverMode = 'scroll' | 'prediction'
type TooltipItem = {
  axisValue?: number | string
  marker?: string
  seriesId?: string
  seriesName?: string
  value?: unknown
}
type LocalPredictionFit = {
  fitTimeMs: number
  prediction: ProbePrediction
  window: PredictionWindow
  configKey: string
  serverHistoryVersion: number
}

const PREDICTION_HISTORY_WINDOW_MS = 4 * 60 * 60 * 1000

function escapeHtml(value: string): string {
  return value.replace(/[&<>"']/g, (char) => (
    char === '&' ? '&amp;'
      : char === '<' ? '&lt;'
      : char === '>' ? '&gt;'
      : char === '"' ? '&quot;'
      : '&#39;'
  ))
}

function formatScrollTooltip(params: unknown, anchorMs: number, unit: Unit): string {
  const items = (Array.isArray(params) ? params : [params]) as TooltipItem[]
  const first = items[0]
  if (!first) return ''
  const axisOffset = Number(first.axisValue)
  const pointOffset = Number.isFinite(axisOffset)
    ? axisOffset
    : Array.isArray(first.value) && typeof first.value[0] === 'number'
      ? first.value[0]
      : Number.NaN
  if (!Number.isFinite(pointOffset)) return ''
  const clockLabel = new Date(anchorMs + pointOffset).toLocaleTimeString()
  const relativeLabel = formatRelativeOffset(pointOffset)
  const header = `${escapeHtml(clockLabel)} (${escapeHtml(relativeLabel)})`
  const rows = items.map((item) => {
    const raw = Array.isArray(item.value) ? item.value[1] : item.value
    const formatted = typeof raw === 'number' && Number.isFinite(raw) ? `${raw}°${unit}` : '—'
    return `${item.marker ?? ''}${escapeHtml(item.seriesName ?? '')}: <strong>${formatted}</strong>`
  })
  return [header, ...rows].join('<br/>')
}

function formatPredictionTooltip(params: unknown, nowMs: number, unit: Unit): string {
  const items = (Array.isArray(params) ? params : [params]) as TooltipItem[]
  const first = items[0]
  if (!first) return ''
  const axisTs = Number(first.axisValue)
  const pointTs = Number.isFinite(axisTs)
    ? axisTs
    : Array.isArray(first.value) && typeof first.value[0] === 'number'
      ? first.value[0]
      : Number.NaN
  if (!Number.isFinite(pointTs)) return ''
  const isFuture = pointTs > nowMs + 5_000
  const clockLabel = new Date(pointTs).toLocaleTimeString()
  const header = isFuture ? `${escapeHtml(clockLabel)} (projected)` : escapeHtml(clockLabel)
  const rows = items.map((item) => {
    const raw = Array.isArray(item.value) ? item.value[1] : item.value
    const formatted = typeof raw === 'number' && Number.isFinite(raw) ? `${raw}°${unit}` : '—'
    const isForecastSeries = typeof item.seriesId === 'string' && item.seriesId.endsWith(':forecast')
    const suffix = isForecastSeries && !isFuture ? ' (projected)' : ''
    return `${item.marker ?? ''}${escapeHtml(item.seriesName ?? '')}${suffix}: <strong>${formatted}</strong>`
  })
  return [header, ...rows].join('<br/>')
}

export default function ProbeSensorModal({
  probe,
  history,
  unit,
  initialWindowId = '10m',
  onClose,
}: {
  probe: ProbeInfo
  history: Snapshot[]
  unit: Unit
  initialWindowId?: HistoryWindowId
  onClose: () => void
}) {
  const titleId = useId()
  const container = useRef<HTMLDivElement>(null)
  const chart = useRef<EChartsType>(null)
  const [mode, setMode] = useState<PopoverMode>('scroll')
  const [windowId, setWindowId] = useState<HistoryWindowId>(initialWindowId)
  const [serverHistory, setServerHistory] = useState<{
    snapshots: Snapshot[]; bucketSeconds: number; version: number
  }>({ snapshots: [], bucketSeconds: 2, version: 0 })
  const [predictionFit, setPredictionFit] = useState<LocalPredictionFit | null>(null)
  const previousMode = useRef<PopoverMode>(mode)

  const selectedWindow = HISTORY_WINDOWS.find((option) => option.id === windowId) ?? HISTORY_WINDOWS[1]
  const latestFeed = history.at(-1)
  const feedKey = latestFeed ? `${latestFeed.source}:${latestFeed.device_id}` : ''
  const nowMs = Date.now()
  const predictionHistorySeconds = computePredictionHistorySeconds([probe], nowMs)
  const fetchWindowSeconds = mode === 'prediction'
    ? predictionHistorySeconds
    : Math.max(Math.round(selectedWindow.ms / 1000), predictionHistorySeconds)

  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [onClose])

  useEffect(() => {
    const controller = new AbortController()
    fetch(`/api/v1/telemetry/history?window_seconds=${fetchWindowSeconds}&include_shaft=true`, {
      cache: 'no-store',
      signal: controller.signal,
    })
      .then((response) => response.ok ? response.json() : null)
      .then((body: { snapshots?: Snapshot[]; bucket_seconds?: number } | null) => {
        if (!controller.signal.aborted && body && Array.isArray(body.snapshots)) {
          setServerHistory((prev) => ({
            snapshots: body.snapshots!,
            bucketSeconds: body.bucket_seconds ?? 2,
            version: prev.version + 1,
          }))
        }
      })
      .catch(() => {})
    return () => controller.abort()
  }, [feedKey, fetchWindowSeconds])

  const activeMergeMs = mode === 'prediction'
    ? Math.max(predictionHistorySeconds * 1000, PREDICTION_HISTORY_WINDOW_MS)
    : selectedWindow.ms

  const { snapshots: visibleHistory, stride, recentCutoff } = mergeHistoryWindow(
    serverHistory.snapshots,
    history,
    activeMergeMs,
    nowMs,
    mode === 'prediction' ? 900 : 600,
  )

  const predictionConfigKey = useMemo(() => (
    `${feedKey}|${probe.id}:${probe.name}:${probe.food_type ?? ''}:${probe.target_temp_c ?? ''}:${probe.target_ambient_c ?? ''}:${probe.known_thickness_mm ?? ''}:${probe.prediction_started_at ?? ''}:${probe.resting_started_at ?? ''}`
  ), [feedKey, probe])

  useEffect(() => {
    if (mode !== 'prediction') return
    const shouldRefit = predictionFit === null
      || predictionFit.configKey !== predictionConfigKey
      || predictionFit.serverHistoryVersion !== serverHistory.version
      || nowMs - predictionFit.fitTimeMs >= PREDICTION_REFIT_INTERVAL_MS
    if (!shouldRefit) return

    const prediction = predictProbe(visibleHistory, probe, nowMs)
    const window = computePredictionWindow([prediction], nowMs)
    setPredictionFit({
      fitTimeMs: nowMs,
      prediction,
      window,
      configKey: predictionConfigKey,
      serverHistoryVersion: serverHistory.version,
    })
  }, [mode, nowMs, predictionConfigKey, predictionFit, probe, serverHistory.version, visibleHistory])

  useEffect(() => {
    const element = container.current
    if (!element) return
    const instance = init(element, undefined, { renderer: 'canvas' })
    chart.current = instance
    const observer = new ResizeObserver(() => instance.resize())
    observer.observe(element)
    return () => {
      observer.disconnect()
      instance.dispose()
      chart.current = null
    }
  }, [])

  const validTimestamps = visibleHistory.flatMap((snapshot) => (
    snapshot.readings.some((entry) => (
      entry.probe_id === probe.id
      && entry.quality === 'valid'
      && (entry.sensor_type === 'food_core' || entry.sensor_type === 'internal_shaft' || entry.sensor_type === 'ambient')
    ))
      ? [Date.parse(snapshot.observed_at)]
      : []
  ))
  const earliestValid = validTimestamps[0]
  const anchorNow = Math.max(nowMs, validTimestamps.at(-1) ?? 0)
  const sourceLabel = (visibleHistory.at(-1) ?? latestFeed)?.source === 'simulator' ? 'Simulated readings' : 'Probe readings'

  let subtitle = ''
  if (mode === 'prediction') {
    const fitLabel = predictionFit
      ? `Updated ${new Date(predictionFit.fitTimeMs).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit', second: '2-digit' })} · Refits every 30s`
      : 'Preparing projection…'
    subtitle = `Auto-sized prediction window · ${fitLabel} · ${sourceLabel}`
  } else if (earliestValid === undefined) {
    subtitle = `No valid readings in the last ${selectedWindow.label} · ${sourceLabel}`
  } else {
    const spanMs = Math.min(selectedWindow.ms, Math.max(0, anchorNow - earliestValid))
    subtitle = spanMs < selectedWindow.ms * 0.9
      ? `Showing last ${formatHistorySpan(spanMs)} (of ${selectedWindow.label} requested) · ${sourceLabel}`
      : `Last ${selectedWindow.label} · ${sourceLabel}`
  }

  useEffect(() => {
    const instance = chart.current
    if (!instance) return
    const modeChanged = previousMode.current !== mode
    previousMode.current = mode
    const legendNames = PROFILE_DEPTH_SERIES.map((d) => d.label)

    if (mode === 'prediction') {
      if (!isProbeOnHeat(probe)) {
        instance.setOption({
          animation: false,
          aria: { enabled: true },
          legend: { top: 6, data: [] },
          series: [],
        }, { notMerge: true })
        return
      }
      const predWindow = predictionFit?.window ?? {
        startMs: nowMs - 10 * 60_000,
        endMs: nowMs + 15 * 60_000,
        fitTimeMs: nowMs,
      }
      const pred = predictionFit?.prediction
      const startTs = probe.prediction_started_at ? Date.parse(probe.prediction_started_at) : Number.NaN
      const restTs = probe.resting_started_at ? Date.parse(probe.resting_started_at) : Number.NaN
      const series: LineSeriesOption[] = []

      PROFILE_DEPTH_SERIES.forEach((depth, idx) => {
        const actualAll = buildProbeSeriesData(
          visibleHistory,
          probe.id,
          depth.sensorType,
          unit,
          {
            saved: false,
            recentCutoff,
            stride,
            bucketSeconds: serverHistory.bucketSeconds,
            sensorIndex: depth.sensorIndex,
          },
        )
        const actual = actualAll.filter(([ts]) => ts >= predWindow.startMs)
        const markLineData: Record<string, unknown>[] = []
        if (idx === 0) {
          markLineData.push({
            xAxis: nowMs,
            name: 'Now',
            lineStyle: { color: '#9fb0c0', type: 'solid', width: 1 },
            label: { show: true, formatter: 'Now', color: '#c0cbd6', position: 'insideEndTop' },
          })
          if (Number.isFinite(startTs) && startTs >= predWindow.startMs && startTs <= nowMs) {
            markLineData.push({
              xAxis: startTs,
              name: 'On heat',
              lineStyle: { color: '#ffbe76', type: 'dotted', width: 1 },
              label: { show: true, formatter: 'On heat', color: '#ffbe76', position: 'insideStartTop' },
            })
          }
          if (Number.isFinite(restTs) && restTs >= predWindow.startMs && restTs <= nowMs) {
            markLineData.push({
              xAxis: restTs,
              name: 'Resting',
              lineStyle: { color: '#8eb9ff', type: 'dotted', width: 1 },
              label: { show: true, formatter: 'Resting', color: '#8eb9ff', position: 'insideMiddleTop' },
            })
          }
          if (
            probe.target_temp_c != null
            && Number.isFinite(probe.target_temp_c)
            && pred
            && pred.state !== 'disabled'
            && pred.state !== 'not_started'
            && pred.state !== 'removed'
          ) {
            const targetDisplay = celsiusToDisplay(probe.target_temp_c, unit)
            markLineData.push({
              yAxis: targetDisplay,
              name: `${probe.name} target`,
              lineStyle: { color: depth.color, type: 'dotted', width: 1, opacity: 0.8 },
              label: {
                show: true,
                formatter: `${targetDisplay}°${unit}`,
                color: depth.color,
                position: 'insideEndTop',
              },
            })
          }
        }

        series.push({
          id: `${probe.id}:${depth.key}`,
          name: depth.label,
          type: 'line',
          animation: false,
          itemStyle: { color: depth.color },
          lineStyle: { color: depth.color, width: depth.width },
          showSymbol: actual.length < 3,
          markLine: markLineData.length > 0 ? {
            symbol: 'none',
            silent: true,
            animation: false,
            data: markLineData as never,
          } : undefined,
          data: actual,
        })
      })

      if (pred && (pred.state === 'estimated' || pred.state === 'beyond_horizon') && pred.points.length >= 2) {
        series.push({
          id: `${probe.id}:core:forecast`,
          name: 'Food core',
          type: 'line',
          animation: false,
          showSymbol: false,
          itemStyle: { color: '#ffbf85' },
          lineStyle: { color: '#ffbf85', type: 'dashed', width: 2.2, opacity: 0.85 },
          data: pred.points.map(([ts, tempC]) => [ts, celsiusToDisplay(tempC, unit)]),
        })
      }
      if (pred && pred.ambient.state !== 'unavailable') {
        const ambPoints = buildAmbientProjectionPoints(
          pred.ambient,
          predWindow.fitTimeMs,
          predWindow.endMs,
          unit,
        )
        if (ambPoints.length >= 2) {
          series.push({
            id: `${probe.id}:amb:forecast`,
            name: 'Ambient',
            type: 'line',
            animation: false,
            showSymbol: false,
            itemStyle: { color: '#9fb0c0' },
            lineStyle: { color: '#9fb0c0', type: 'dashed', width: 1.6, opacity: 0.8 },
            data: ambPoints,
          })
        }
      }

      instance.setOption({
        animation: false,
        aria: { enabled: true },
        textStyle: { color: '#d1dbe4' },
        tooltip: {
          trigger: 'axis',
          formatter: (params: unknown) => formatPredictionTooltip(params, nowMs, unit),
        },
        legend: { top: 6, data: legendNames, textStyle: { color: '#d1dbe4' } },
        grid: { left: 60, right: 26, top: 52, bottom: 34 },
        xAxis: {
          type: 'time',
          min: predWindow.startMs,
          max: predWindow.endMs,
          axisLabel: { color: '#c0cbd6', hideOverlap: true },
        },
        yAxis: {
          type: 'value',
          scale: true,
          axisLabel: { color: '#c0cbd6', formatter: `{value}°${unit}` },
          splitLine: { lineStyle: { color: '#374655' } },
        },
        series,
      }, modeChanged ? { notMerge: true } : { replaceMerge: ['series'] })
      return
    }

    const rawEntries = PROFILE_DEPTH_SERIES.map((depth) => ({
      id: `${probe.id}:${depth.key}`,
      name: depth.label,
      color: depth.color,
      width: depth.width,
      data: buildProbeSeriesData(visibleHistory, probe.id, depth.sensorType, unit, {
        saved: false,
        recentCutoff,
        stride,
        bucketSeconds: serverHistory.bucketSeconds,
        sensorIndex: depth.sensorIndex,
      }),
    }))
    const scrollAnchorMs = computeScrollAnchorMs(nowMs, rawEntries.map((entry) => entry.data), anchorNow)

    const series: LineSeriesOption[] = rawEntries.map((entry) => ({
      id: entry.id,
      name: entry.name,
      type: 'line',
      animation: false,
      itemStyle: { color: entry.color },
      lineStyle: { color: entry.color, width: entry.width },
      showSymbol: visibleHistory.length < 3,
      data: toRelativeSeriesData(entry.data, scrollAnchorMs),
    }))

    instance.setOption({
      animation: false,
      aria: { enabled: true },
      textStyle: { color: '#d1dbe4' },
      tooltip: {
        trigger: 'axis',
        formatter: (params: unknown) => formatScrollTooltip(params, scrollAnchorMs, unit),
      },
      legend: { top: 6, data: legendNames, textStyle: { color: '#d1dbe4' } },
      grid: { left: 60, right: 22, top: 52, bottom: 34 },
      xAxis: {
        type: 'value',
        min: -selectedWindow.ms,
        max: 0,
        interval: selectedWindow.tickMs,
        axisLabel: {
          color: '#c0cbd6',
          hideOverlap: true,
          showMinLabel: true,
          showMaxLabel: true,
          alignMinLabel: 'left',
          alignMaxLabel: 'right',
          formatter: (value: number) => formatRelativeAxisTick(value, scrollAnchorMs),
        },
        splitLine: { show: true, lineStyle: { color: '#273340' } },
      },
      yAxis: {
        type: 'value',
        scale: true,
        axisLabel: { color: '#c0cbd6', formatter: `{value}°${unit}` },
        splitLine: { lineStyle: { color: '#374655' } },
      },
      series,
    }, modeChanged ? { notMerge: true } : { replaceMerge: ['series'] })
  }, [
    anchorNow, mode, nowMs, predictionFit, probe, recentCutoff,
    selectedWindow.ms, selectedWindow.tickMs, serverHistory.bucketSeconds, stride, unit, visibleHistory,
  ])

  const pred = predictionFit?.prediction
  const probeOnHeat = isProbeOnHeat(probe)

  return (
    <div
      className="probe-plot-backdrop"
      role="presentation"
      onClick={(event) => {
        if (event.target === event.currentTarget) onClose()
      }}
    >
      <div
        className="probe-plot-popover"
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
      >
        <div className="probe-plot-header">
          <div>
            <h2 id={titleId}>{probe.name} · Sensor overlay</h2>
            <p>{subtitle}</p>
          </div>
          <button
            type="button"
            className="probe-plot-close"
            aria-label="Close sensor plot"
            onClick={onClose}
          >
            ×
          </button>
        </div>

        <div className="session-controls">
          <label>
            Mode
            <select value={mode} onChange={(event) => setMode(event.target.value as PopoverMode)}>
              <option value="scroll">Scrolling</option>
              <option value="prediction">Prediction</option>
            </select>
          </label>
          <label className={mode === 'prediction' ? 'control-disabled' : undefined}>
            Window
            <select
              value={windowId}
              disabled={mode === 'prediction'}
              title={mode === 'prediction' ? 'Window is auto-sized in Prediction mode' : undefined}
              onChange={(event) => setWindowId(event.target.value as HistoryWindowId)}
            >
              {HISTORY_WINDOWS.map((option) => (
                <option key={option.id} value={option.id}>{option.label}</option>
              ))}
            </select>
          </label>
        </div>

        {mode === 'prediction' && !probeOnHeat && (
          <p className="prediction-empty" role="status">
            {probe.name} is not marked On heat. Mark it On heat on the dashboard to view predictions, or switch to Scrolling mode.
          </p>
        )}

        {mode === 'prediction' && probeOnHeat && pred && (
          <ul className="prediction-summary" aria-label="Probe prediction summary">
            <li>
              <span className="prediction-dot" style={{ background: '#ffbf85' }} aria-hidden="true" />
              <strong>{probe.name}{pred.foodType !== 'general' ? ` (${pred.foodLabel})` : ''}</strong>
              {pred.targetTempC != null ? ` → ${celsiusToDisplay(pred.targetTempC, unit)}°${unit}` : ''}:{' '}
              <span>{formatPredictionSummary(pred, unit)}</span>
            </li>
          </ul>
        )}

        <div ref={container} className="temperature-chart probe-plot-chart" />
      </div>
    </div>
  )
}

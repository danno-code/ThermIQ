import { useEffect, useId, useMemo, useRef, useState } from 'react'
import { LineChart, type LineSeriesOption } from 'echarts/charts'
import {
  AriaComponent, GridComponent, LegendComponent, MarkLineComponent, TooltipComponent,
} from 'echarts/components'
import { init, use, type EChartsType } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import {
  PREDICTION_REFIT_INTERVAL_MS, buildAmbientProjectionPoints, celsiusToDisplay,
  computePredictionWindow, formatPredictionSummary, predictProbe,
  type PredictionWindow, type ProbePrediction,
} from './prediction.ts'
import type { Snapshot, Unit } from './telemetry.ts'

use([AriaComponent, GridComponent, LegendComponent, MarkLineComponent, LineChart, TooltipComponent, CanvasRenderer])

type Channel = 'food_core' | 'ambient'
type ChartMode = 'standard' | 'prediction'
type TooltipItem = {
  axisValue?: number | string
  marker?: string
  seriesId?: string
  seriesName?: string
  value?: unknown
}
type PredictionFit = {
  fitTimeMs: number
  predictions: ProbePrediction[]
  window: PredictionWindow
  configKey: string
}

const colors = ['#67ddc7', '#8eb9ff', '#e5a2f5', '#ffbe76']

function escapeHtml(value: string): string {
  return value.replace(/[&<>"']/g, (char) => (
    char === '&' ? '&amp;'
      : char === '<' ? '&lt;'
      : char === '>' ? '&gt;'
      : char === '"' ? '&quot;'
      : '&#39;'
  ))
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

function buildProbePoints(
  history: Snapshot[],
  probeId: string,
  channel: Channel,
  unit: Unit,
): [number, number | null][] {
  return history.flatMap((snapshot, index) => {
    const timestamp = Date.parse(snapshot.observed_at)
    const reading = snapshot.readings.find((entry) => (
      entry.probe_id === probeId && entry.sensor_type === channel && entry.quality === 'valid'
    ))
    const raw = reading?.temperature_c
    const value = raw == null ? null : Number((unit === 'F' ? raw * 9 / 5 + 32 : raw).toFixed(1))
    const previous = history[index - 1]
    if (previous && timestamp - Date.parse(previous.observed_at) > 6000) {
      return [[timestamp - 1, null] as [number, number | null], [timestamp, value] as [number, number | null]]
    }
    return [[timestamp, value] as [number, number | null]]
  })
}

type Timeline = { start: number; end: number; playhead: number; events: { time: number; label: string }[] }

export default function TemperatureChart({
  history,
  unit,
  saved = false,
  timeline,
  readOnly = false,
  onPredictionsChange,
  onStartAllOnHeat,
}: {
  history: Snapshot[]
  unit: Unit
  saved?: boolean
  timeline?: Timeline
  readOnly?: boolean
  onPredictionsChange?: (predictions: Record<string, ProbePrediction>) => void
  onStartAllOnHeat?: () => Promise<void>
}) {
  const titleId = useId()
  const container = useRef<HTMLDivElement>(null)
  const chart = useRef<EChartsType>(null)
  const [channel, setChannel] = useState<Channel>('food_core')
  const [mode, setMode] = useState<ChartMode>('standard')
  const [startingAll, setStartingAll] = useState(false)
  const effectiveMode: ChartMode = saved ? 'standard' : mode
  const previousMode = useRef<ChartMode>(effectiveMode)
  const [predictionFit, setPredictionFit] = useState<PredictionFit | null>(null)

  const latestFeed = history.at(-1)
  const feedKey = latestFeed ? `${latestFeed.source}:${latestFeed.device_id}` : ''
  const probes = latestFeed?.probes ?? []
  const nowMs = Date.now()
  const hasActiveTargets = probes.some(
    (probe) => probe.prediction_started_at != null || probe.target_temp_c != null,
  )
  const needsPredictions = !saved && (effectiveMode === 'prediction' || hasActiveTargets)

  const predictionConfigKey = useMemo(() => (
    `${feedKey}|${probes.map((p) => (
      `${p.id}:${p.name}:${p.food_type ?? ''}:${p.target_temp_c ?? ''}:${p.target_ambient_c ?? ''}:${p.prediction_started_at ?? ''}`
    )).join(',')}`
  ), [feedKey, probes])

  useEffect(() => {
    if (!needsPredictions) {
      if (predictionFit !== null) {
        setPredictionFit(null)
        onPredictionsChange?.({})
      }
      return
    }
    const shouldRefit = predictionFit === null
      || predictionFit.configKey !== predictionConfigKey
      || nowMs - predictionFit.fitTimeMs >= PREDICTION_REFIT_INTERVAL_MS

    if (!shouldRefit) return

    const fitTimeMs = nowMs
    const predictions = probes.map((probe) => predictProbe(history, probe, fitTimeMs))
    const window = computePredictionWindow(predictions, fitTimeMs)
    const nextFit: PredictionFit = {
      fitTimeMs,
      predictions,
      window,
      configKey: predictionConfigKey,
    }
    setPredictionFit(nextFit)
    if (onPredictionsChange) {
      onPredictionsChange(Object.fromEntries(predictions.map((p) => [p.probeId, p])))
    }
  }, [history, needsPredictions, nowMs, onPredictionsChange, predictionConfigKey, predictionFit, probes])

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

  const predictionLiveNowMs = effectiveMode === 'prediction' ? nowMs : 0

  useEffect(() => {
    const latest = history.at(-1)
    const activeProbes = latest?.probes ?? []
    const isPrediction = effectiveMode === 'prediction'
    const modeChanged = previousMode.current !== effectiveMode
    previousMode.current = effectiveMode

    if (isPrediction) {
      const predWindow = predictionFit?.window ?? {
        startMs: predictionLiveNowMs - 10 * 60_000,
        endMs: predictionLiveNowMs + 15 * 60_000,
        fitTimeMs: predictionLiveNowMs,
      }
      const predictionsByProbe = new Map(
        (predictionFit?.predictions ?? []).map((entry) => [entry.probeId, entry]),
      )
      const heatStartMarkers = [...new Set(
        activeProbes
          .map((p) => (p.prediction_started_at ? Date.parse(p.prediction_started_at) : Number.NaN))
          .filter((ts) => Number.isFinite(ts) && ts >= predWindow.startMs && ts <= predictionLiveNowMs),
      )]

      const series: LineSeriesOption[] = []
      activeProbes.forEach((probe, index) => {
        const color = colors[index % colors.length]
        const pred = predictionsByProbe.get(probe.id)
        const actual = buildProbePoints(history, probe.id, channel, unit)
          .filter(([ts]) => ts >= predWindow.startMs)

        const markLineData: Record<string, unknown>[] = []
        if (index === 0) {
          markLineData.push({
            xAxis: predictionLiveNowMs,
            name: 'Now',
            lineStyle: { color: '#9fb0c0', type: 'solid', width: 1 },
            label: { show: true, formatter: 'Now', color: '#c0cbd6', position: 'insideEndTop' },
          })
          for (const startTs of heatStartMarkers) {
            markLineData.push({
              xAxis: startTs,
              name: 'On heat',
              lineStyle: { color: '#ffbe76', type: 'dotted', width: 1 },
              label: { show: true, formatter: 'On heat', color: '#ffbe76', position: 'insideStartTop' },
            })
          }
        }
        if (
          channel === 'food_core'
          && probe.target_temp_c != null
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
            lineStyle: { color, type: 'dotted', width: 1, opacity: 0.7 },
            label: {
              show: true,
              formatter: `${targetDisplay}°${unit}`,
              color,
              position: 'insideEndTop',
            },
          })
        }

        series.push({
          id: probe.id,
          name: probe.name,
          type: 'line',
          animation: false,
          itemStyle: { color },
          lineStyle: { color, width: 2 },
          showSymbol: actual.length < 3,
          markLine: markLineData.length > 0 ? {
            symbol: 'none',
            silent: true,
            animation: false,
            data: markLineData as never,
          } : undefined,
          data: actual,
        })

        if (channel === 'food_core') {
          if (pred && (pred.state === 'estimated' || pred.state === 'beyond_horizon') && pred.points.length >= 2) {
            series.push({
              id: `${probe.id}:forecast`,
              name: probe.name,
              type: 'line',
              animation: false,
              showSymbol: false,
              itemStyle: { color },
              lineStyle: { color, type: 'dashed', width: 2, opacity: 0.85 },
              data: pred.points.map(([ts, tempC]) => [ts, celsiusToDisplay(tempC, unit)]),
            })
          }
        } else if (pred && pred.ambient.state !== 'unavailable') {
          const ambPoints = buildAmbientProjectionPoints(
            pred.ambient,
            predWindow.fitTimeMs,
            predWindow.endMs,
            unit,
          )
          if (ambPoints.length >= 2) {
            series.push({
              id: `${probe.id}:forecast`,
              name: probe.name,
              type: 'line',
              animation: false,
              showSymbol: false,
              itemStyle: { color },
              lineStyle: { color, type: 'dashed', width: 2, opacity: 0.85 },
              data: ambPoints,
            })
          }
        }
      })

      chart.current?.setOption({
        animation: false,
        aria: { enabled: true },
        color: colors,
        textStyle: { color: '#d1dbe4' },
        tooltip: {
          trigger: 'axis',
          formatter: (params: unknown) => formatPredictionTooltip(params, predictionLiveNowMs, unit),
        },
        legend: { top: 6, data: activeProbes.map((p) => p.name), textStyle: { color: '#d1dbe4' } },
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

    const series: LineSeriesOption[] = activeProbes.map((probe, index) => ({
      name: probe.name,
      type: 'line',
      markLine: index === 0 && timeline ? {
        symbol: 'none',
        animation: false,
        label: { show: false },
        data: [
          ...timeline.events.map((event) => ({
            xAxis: event.time, name: event.label, lineStyle: { color: '#ffbe76' },
          })),
          { xAxis: timeline.playhead, name: 'Replay position', lineStyle: { color: '#ffffff', type: 'solid' } },
        ],
      } : undefined,
      showSymbol: history.length < 3,
      data: buildProbePoints(history, probe.id, channel, unit),
    }))
    chart.current?.setOption({
      aria: { enabled: true },
      color: colors,
      textStyle: { color: '#d1dbe4' },
      tooltip: { trigger: 'axis' },
      legend: { top: 6, textStyle: { color: '#d1dbe4' } },
      grid: { left: 60, right: 22, top: 52, bottom: 34 },
      xAxis: { type: 'time', min: timeline?.start, max: timeline?.end, axisLabel: { color: '#c0cbd6', hideOverlap: true } },
      yAxis: {
        type: 'value',
        scale: true,
        axisLabel: { color: '#c0cbd6', formatter: `{value}°${unit}` },
        splitLine: { lineStyle: { color: '#374655' } },
      },
      series,
    }, modeChanged ? { notMerge: true } : { replaceMerge: ['series'] })
  }, [channel, effectiveMode, history, predictionFit, predictionLiveNowMs, timeline, unit])

  async function handleStartAll() {
    if (!onStartAllOnHeat) return
    setStartingAll(true)
    try {
      await onStartAllOnHeat()
    } finally {
      setStartingAll(false)
    }
  }

  const sourceLabel = latestFeed?.source === 'simulator' ? 'Simulated readings' : 'Probe readings'
  const subtitle = saved
    ? `Saved cook history · ${sourceLabel}`
    : effectiveMode === 'prediction'
      ? `Auto-sized prediction window · ${
        predictionFit
          ? `Updated ${new Date(predictionFit.fitTimeMs).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit', second: '2-digit' })} · Refits every 30s`
          : 'Preparing projection…'
      } · ${sourceLabel}`
      : `Last 10 minutes in this tab · ${sourceLabel}`

  return (
    <section className="history" aria-labelledby={titleId}>
      <div className="history-header">
        <div>
          <h2 id={titleId}>{saved ? 'Saved temperatures' : 'Recent temperatures'}</h2>
          <p>{subtitle}</p>
        </div>
        <div className="session-controls">
          {!saved && (
            <label>
              Mode
              <select value={mode} onChange={(event) => setMode(event.target.value as ChartMode)}>
                <option value="standard">Standard</option>
                <option value="prediction">Prediction</option>
              </select>
            </label>
          )}
          <label>
            Channel
            <select value={channel} onChange={(event) => setChannel(event.target.value as Channel)}>
              <option value="food_core">Food core</option>
              <option value="ambient">Ambient</option>
            </select>
          </label>
          {effectiveMode === 'prediction' && !readOnly && onStartAllOnHeat && probes.length > 0 && (
            <button
              type="button"
              disabled={startingAll}
              title="Mark all probes as placed on/in heat right now"
              onClick={() => void handleStartAll()}
            >
              {startingAll ? 'Starting…' : 'All on heat now'}
            </button>
          )}
        </div>
      </div>
      {effectiveMode === 'prediction' && predictionFit && (
        <ul className="prediction-summary" aria-label="Prediction readouts">
          {predictionFit.predictions.map((entry, index) => {
            const color = colors[index % colors.length]
            const foodBadge = entry.foodType !== 'general' ? ` (${entry.foodLabel})` : ''
            if (channel === 'ambient') {
              const steadyText = entry.ambient.steadyStateC != null
                ? `${celsiusToDisplay(entry.ambient.steadyStateC, unit)}°${unit} (${entry.ambient.state})`
                : 'Unavailable'
              const cookerTag = entry.targetAmbientC != null
                ? ` · cooker ${celsiusToDisplay(entry.targetAmbientC, unit)}°${unit}`
                : ''
              return (
                <li key={entry.probeId}>
                  <span className="prediction-dot" style={{ background: color }} aria-hidden="true" />
                  <strong>{entry.probeName}{foodBadge}</strong>: steady ambient {steadyText}{cookerTag}
                </li>
              )
            }
            const targetText = entry.targetTempC != null
              ? `→ ${celsiusToDisplay(entry.targetTempC, unit)}°${unit}`
              : ''
            const modelTag = entry.state === 'estimated' && entry.model === 'two_node'
              ? ` · ${entry.submergedShaftCount} shaft`
              : ''
            return (
              <li key={entry.probeId}>
                <span className="prediction-dot" style={{ background: color }} aria-hidden="true" />
                <strong>{entry.probeName}{foodBadge}</strong>{targetText ? ` ${targetText}` : ''}:{' '}
                <span>{formatPredictionSummary(entry, unit)}{modelTag}</span>
              </li>
            )
          })}
        </ul>
      )}
      <div ref={container} className="temperature-chart" />
    </section>
  )
}

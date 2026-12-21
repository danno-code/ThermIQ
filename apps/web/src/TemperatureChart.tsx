import { useEffect, useId, useMemo, useRef, useState } from 'react'
import { LineChart, type LineSeriesOption } from 'echarts/charts'
import {
  AriaComponent, GridComponent, LegendComponent, LegendScrollComponent, MarkLineComponent, TooltipComponent,
} from 'echarts/components'
import { init, use, type EChartsType } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import {
  HISTORY_WINDOWS, buildProbeSeriesData, computeScrollAnchorMs, formatHistorySpan,
  formatRelativeAxisTick, formatRelativeOffset, mergeHistoryWindow, toRelativeSeriesData,
  type HistoryChannel, type HistoryWindowId,
} from './history.ts'
import {
  PREDICTION_REFIT_INTERVAL_MS, buildAmbientProjectionPoints, celsiusToDisplay,
  computePredictionHistorySeconds, computePredictionWindow, formatPredictionSummary, predictProbe,
  type PredictionWindow, type ProbePrediction,
} from './prediction.ts'
import {
  PROFILE_DEPTH_SERIES, buildEyeChartSeriesEntries, buildProbeAmbientReadouts,
  filterOnHeatProbesWithIndex, isProbeOnHeat, resolveDisplayedProbesWithIndex,
  resolveEyeChartMode,
} from './probeOverlay.ts'
import type { Snapshot, Unit } from './telemetry.ts'

use([
  AriaComponent, GridComponent, LegendComponent, LegendScrollComponent, MarkLineComponent,
  LineChart, TooltipComponent, CanvasRenderer,
])

type Channel = HistoryChannel | `profile:${string}`
type ChartMode = 'scroll' | 'prediction'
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
  serverHistoryVersion: number
}

const colors = ['#67ddc7', '#8eb9ff', '#e5a2f5', '#ffbe76']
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

type Timeline = { start: number; end: number; playhead: number; events: { time: number; label: string }[] }

export default function TemperatureChart({
  history,
  unit,
  saved = false,
  timeline,
  readOnly = false,
  eyeChartModesEnabled = false,
  onWindowChange,
  onPredictionsChange,
  onStartAllOnHeat,
}: {
  history: Snapshot[]
  unit: Unit
  saved?: boolean
  timeline?: Timeline
  readOnly?: boolean
  eyeChartModesEnabled?: boolean
  onWindowChange?: (windowId: HistoryWindowId) => void
  onPredictionsChange?: (predictions: Record<string, ProbePrediction>) => void
  onStartAllOnHeat?: () => Promise<void>
}) {
  const titleId = useId()
  const container = useRef<HTMLDivElement>(null)
  const chart = useRef<EChartsType>(null)
  const [channel, setChannel] = useState<Channel>('food_core')
  const [windowId, setWindowId] = useState<HistoryWindowId>('10m')
  const [mode, setMode] = useState<ChartMode>('scroll')
  const [plotEyeChart, setPlotEyeChart] = useState(false)
  const [activeCookOnly, setActiveCookOnly] = useState<boolean>(() => {
    try {
      return window.localStorage.getItem('thermiq.activeCookOnly') !== '0'
    } catch {
      return true
    }
  })
  const [startingAll, setStartingAll] = useState(false)
  const activeEyeChart = !saved && eyeChartModesEnabled && plotEyeChart
  const effectiveMode: ChartMode = resolveEyeChartMode(mode, activeEyeChart)
  const previousMode = useRef<string>(saved ? 'saved' : effectiveMode)

  function toggleActiveCookOnly(next: boolean) {
    setActiveCookOnly(next)
    try {
      window.localStorage.setItem('thermiq.activeCookOnly', next ? '1' : '0')
    } catch {
      // Ignore storage failures
    }
  }

  useEffect(() => {
    if (!eyeChartModesEnabled && plotEyeChart) {
      setPlotEyeChart(false)
    }
  }, [eyeChartModesEnabled, plotEyeChart])
  const [serverHistory, setServerHistory] = useState<{
    snapshots: Snapshot[]; bucketSeconds: number; version: number
  }>({
    snapshots: [], bucketSeconds: 2, version: 0,
  })
  const [predictionFit, setPredictionFit] = useState<PredictionFit | null>(null)

  const selectedWindow = HISTORY_WINDOWS.find((option) => option.id === windowId) ?? HISTORY_WINDOWS[1]
  const latestFeed = history.at(-1)
  const feedKey = latestFeed ? `${latestFeed.source}:${latestFeed.device_id}` : ''
  const probes = latestFeed?.probes ?? []

  const profileProbeId = channel.startsWith('profile:') ? channel.slice('profile:'.length) : null
  const activeProfileProbe = profileProbeId ? (probes.find((p) => p.id === profileProbeId) ?? null) : null
  const effectiveChannel: Channel = profileProbeId && !activeProfileProbe ? 'food_core' : channel
  const isShaftProfile = activeProfileProbe !== null

  const nowMs = Date.now()
  const hasActiveTargets = probes.some(
    (probe) => probe.prediction_started_at != null || probe.target_temp_c != null,
  )
  const shouldRunPredictions = !saved && probes.length > 0
  const needsShaftHistory = !saved && (
    effectiveMode === 'prediction' || hasActiveTargets || isShaftProfile || activeEyeChart
  )
  const predictionHistorySeconds = needsShaftHistory ? computePredictionHistorySeconds(probes, nowMs) : 0
  const fetchWindowSeconds = effectiveMode === 'prediction'
    ? predictionHistorySeconds
    : needsShaftHistory
      ? Math.max(Math.round(selectedWindow.ms / 1000), predictionHistorySeconds)
      : Math.round(selectedWindow.ms / 1000)

  useEffect(() => {
    if (saved) return
    const controller = new AbortController()
    const shaftParam = needsShaftHistory ? '&include_shaft=true' : ''
    fetch(`/api/v1/telemetry/history?window_seconds=${fetchWindowSeconds}${shaftParam}`, {
      cache: 'no-store', signal: controller.signal,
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
  }, [feedKey, fetchWindowSeconds, needsShaftHistory, saved])

  const activeMergeMs = effectiveMode === 'prediction'
    ? Math.max(predictionHistorySeconds * 1000, PREDICTION_HISTORY_WINDOW_MS)
    : selectedWindow.ms
  const { snapshots: visibleHistory, stride, recentCutoff } = saved
    ? { snapshots: history, stride: 1, recentCutoff: 0 }
    : mergeHistoryWindow(
      serverHistory.snapshots,
      history,
      activeMergeMs,
      nowMs,
      effectiveMode === 'prediction' ? 900 : 600,
    )

  const predictionSourceHistory = useMemo(() => {
    if (!shouldRunPredictions) return []
    if (effectiveMode === 'prediction') return visibleHistory
    return mergeHistoryWindow(
      serverHistory.snapshots,
      history,
      PREDICTION_HISTORY_WINDOW_MS,
      nowMs,
      900,
    ).snapshots
  }, [effectiveMode, history, nowMs, serverHistory.snapshots, shouldRunPredictions, visibleHistory])

  const predictionConfigKey = useMemo(() => (
    `${feedKey}|${probes.map((p) => (
      `${p.id}:${p.name}:${p.food_type ?? ''}:${p.target_temp_c ?? ''}:${p.target_ambient_c ?? ''}:${p.known_thickness_mm ?? ''}:${p.prediction_started_at ?? ''}:${p.resting_started_at ?? ''}`
    )).join(',')}`
  ), [feedKey, probes])

  // Re-fit predictions every 30 seconds, or immediately on config / mode / backfill change.
  useEffect(() => {
    if (!shouldRunPredictions) {
      if (predictionFit !== null) {
        setPredictionFit(null)
        onPredictionsChange?.({})
      }
      return
    }
    const shouldRefit = predictionFit === null
      || predictionFit.configKey !== predictionConfigKey
      || predictionFit.serverHistoryVersion !== serverHistory.version
      || nowMs - predictionFit.fitTimeMs >= PREDICTION_REFIT_INTERVAL_MS

    if (!shouldRefit) return

    const fitTimeMs = nowMs
    const predictions = probes.map((probe) => (
      predictProbe(predictionSourceHistory, probe, fitTimeMs)
    ))
    const window = computePredictionWindow(predictions, fitTimeMs)
    const nextFit: PredictionFit = {
      fitTimeMs,
      predictions,
      window,
      configKey: predictionConfigKey,
      serverHistoryVersion: serverHistory.version,
    }
    setPredictionFit(nextFit)
    if (onPredictionsChange) {
      onPredictionsChange(Object.fromEntries(predictions.map((p) => [p.probeId, p])))
    }
  }, [
    nowMs,
    onPredictionsChange,
    predictionConfigKey,
    predictionFit,
    predictionSourceHistory,
    probes,
    serverHistory.version,
    shouldRunPredictions,
  ])

  const validTimestamps = visibleHistory.flatMap((snapshot) => (
    snapshot.readings.some((entry) => (
      entry.quality === 'valid' && (
        activeEyeChart
          ? entry.sensor_type === 'food_core' || entry.sensor_type === 'internal_shaft'
          : isShaftProfile
            ? entry.probe_id === activeProfileProbe.id && (
              entry.sensor_type === 'food_core' || entry.sensor_type === 'internal_shaft' || entry.sensor_type === 'ambient'
            )
            : entry.sensor_type === effectiveChannel
      )
    ))
      ? [Date.parse(snapshot.observed_at)]
      : []
  ))
  const earliestValid = validTimestamps[0]
  const anchorNow = Math.max(nowMs, validTimestamps.at(-1) ?? 0)
  const sourceLabel = (visibleHistory.at(-1) ?? latestFeed)?.source === 'simulator' ? 'Simulated readings' : 'Probe readings'
  const filterResolution = resolveDisplayedProbesWithIndex(probes, activeCookOnly, !saved && effectiveMode === 'prediction')
  const eyeChartAmbientReadouts = useMemo(
    () => (activeEyeChart ? buildProbeAmbientReadouts(visibleHistory, filterResolution.items, unit) : []),
    [activeEyeChart, filterResolution.items, unit, visibleHistory],
  )

  let subtitle = `Saved cook history · ${sourceLabel}`
  if (!saved) {
    if (effectiveMode === 'prediction') {
      const fitLabel = predictionFit
        ? `Updated ${new Date(predictionFit.fitTimeMs).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit', second: '2-digit' })} · Refits every 30s`
        : 'Preparing projection…'
      subtitle = `Auto-sized prediction window · ${fitLabel} · ${sourceLabel}`
    } else if (earliestValid === undefined) {
      subtitle = `No valid readings in the last ${selectedWindow.label} · ${sourceLabel}`
    } else {
      const spanMs = Math.min(selectedWindow.ms, Math.max(0, anchorNow - earliestValid))
      const eyeTag = activeEyeChart ? 'Eye chart (core + shafts) · ' : ''
      const filterTag = !isShaftProfile && activeCookOnly
        ? (filterResolution.fellBackToAll ? ' · All probes (none on heat)' : ' · Active cook probes')
        : ''
      subtitle = spanMs < selectedWindow.ms * 0.9
        ? `${eyeTag}Showing last ${formatHistorySpan(spanMs)} (of ${selectedWindow.label} requested)${filterTag} · ${sourceLabel}`
        : `${eyeTag}Last ${selectedWindow.label}${filterTag} · ${sourceLabel}`
    }
  }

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

  const isSavedTimeline = saved
  const scrollNowMs = !saved && effectiveMode === 'scroll' ? nowMs : 0
  const scrollFallbackAnchorMs = !saved && effectiveMode === 'scroll' ? anchorNow : 0
  const predictionLiveNowMs = !saved && effectiveMode === 'prediction' ? nowMs : 0

  useEffect(() => {
    const latest = visibleHistory.at(-1) ?? latestFeed
    const activeProbes = latest?.probes ?? []
    const isScroll = !isSavedTimeline && effectiveMode === 'scroll'
    const isPrediction = !isSavedTimeline && effectiveMode === 'prediction'
    const currentAxisMode = isSavedTimeline ? 'saved' : effectiveMode

    const modeChanged = previousMode.current !== currentAxisMode
    previousMode.current = currentAxisMode

    if (isPrediction) {
      const predWindow = predictionFit?.window ?? {
        startMs: predictionLiveNowMs - 10 * 60_000,
        endMs: predictionLiveNowMs + 15 * 60_000,
        fitTimeMs: predictionLiveNowMs,
      }
      const predictionsByProbe = new Map(
        (predictionFit?.predictions ?? []).map((entry) => [entry.probeId, entry]),
      )

      // Collect unique "On heat" and "Resting" timestamps inside the visible actual range.
      const onHeatIndexed = filterOnHeatProbesWithIndex(activeProbes)
      const heatStartMarkers = [...new Set(
        onHeatIndexed
          .map(({ probe }) => (probe.prediction_started_at ? Date.parse(probe.prediction_started_at) : Number.NaN))
          .filter((ts) => Number.isFinite(ts) && ts >= predWindow.startMs && ts <= predictionLiveNowMs),
      )]
      const restingMarkers = [...new Set(
        onHeatIndexed
          .map(({ probe }) => (probe.resting_started_at ? Date.parse(probe.resting_started_at) : Number.NaN))
          .filter((ts) => Number.isFinite(ts) && ts >= predWindow.startMs && ts <= predictionLiveNowMs),
      )]

      const series: LineSeriesOption[] = []
      let legendNames: string[] = []

      if (isShaftProfile && activeProfileProbe) {
        if (isProbeOnHeat(activeProfileProbe)) {
          const pred = predictionsByProbe.get(activeProfileProbe.id)
          legendNames = PROFILE_DEPTH_SERIES.map((d) => d.label)

          PROFILE_DEPTH_SERIES.forEach((depth, idx) => {
            const actualAll = buildProbeSeriesData(
              visibleHistory,
              activeProfileProbe.id,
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
              for (const restTs of restingMarkers) {
                markLineData.push({
                  xAxis: restTs,
                  name: 'Resting',
                  lineStyle: { color: '#8eb9ff', type: 'dotted', width: 1 },
                  label: { show: true, formatter: 'Resting', color: '#8eb9ff', position: 'insideMiddleTop' },
                })
              }
              if (
                activeProfileProbe.target_temp_c != null
                && Number.isFinite(activeProfileProbe.target_temp_c)
                && pred
                && pred.state !== 'disabled'
                && pred.state !== 'not_started'
                && pred.state !== 'removed'
              ) {
                const targetDisplay = celsiusToDisplay(activeProfileProbe.target_temp_c, unit)
                markLineData.push({
                  yAxis: targetDisplay,
                  name: `${activeProfileProbe.name} target`,
                  lineStyle: { color: depth.color, type: 'dotted', width: 1, opacity: 0.75 },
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
              id: `${activeProfileProbe.id}:${depth.key}`,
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
              id: `${activeProfileProbe.id}:core:forecast`,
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
                id: `${activeProfileProbe.id}:amb:forecast`,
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
        }
      } else {
        const baseChannel: HistoryChannel = effectiveChannel === 'ambient' ? 'ambient' : 'food_core'
        legendNames = onHeatIndexed.map(({ probe }) => probe.name)
        onHeatIndexed.forEach(({ probe, originalIndex }, displayedIndex) => {
          const color = colors[originalIndex % colors.length]
          const pred = predictionsByProbe.get(probe.id)
          const actualAll = buildProbeSeriesData(visibleHistory, probe.id, baseChannel, unit, {
            saved: false, recentCutoff, stride, bucketSeconds: serverHistory.bucketSeconds,
          })
          const actual = actualAll.filter(([ts]) => ts >= predWindow.startMs)

          const markLineData: Record<string, unknown>[] = []
          if (displayedIndex === 0) {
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
            for (const restTs of restingMarkers) {
              markLineData.push({
                xAxis: restTs,
                name: 'Resting',
                lineStyle: { color: '#8eb9ff', type: 'dotted', width: 1 },
                label: { show: true, formatter: 'Resting', color: '#8eb9ff', position: 'insideMiddleTop' },
              })
            }
          }
          if (
            baseChannel === 'food_core'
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

          // Dashed forecast anchored to last 30s fit (Option A: live solid line fills in alongside it).
          if (baseChannel === 'food_core') {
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
      }

      chart.current?.setOption({
        animation: false,
        aria: { enabled: true },
        color: colors,
        textStyle: { color: '#d1dbe4' },
        tooltip: {
          trigger: 'axis',
          formatter: (params: unknown) => formatPredictionTooltip(params, predictionLiveNowMs, unit),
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

    const baseChannel: HistoryChannel = effectiveChannel === 'ambient' ? 'ambient' : 'food_core'
    const displayedIndexed = isSavedTimeline
      ? activeProbes.map((probe, originalIndex) => ({ probe, originalIndex }))
      : resolveDisplayedProbesWithIndex(activeProbes, activeCookOnly, false).items
    const rawEntries = activeEyeChart
      ? buildEyeChartSeriesEntries(visibleHistory, displayedIndexed, unit, {
        recentCutoff,
        stride,
        bucketSeconds: serverHistory.bucketSeconds,
      })
      : isShaftProfile && activeProfileProbe
        ? PROFILE_DEPTH_SERIES.map((depth) => ({
          id: `${activeProfileProbe.id}:${depth.key}`,
          name: depth.label,
          color: depth.color,
          width: depth.width,
          dashed: false,
          data: buildProbeSeriesData(visibleHistory, activeProfileProbe.id, depth.sensorType, unit, {
            saved,
            recentCutoff,
            stride,
            bucketSeconds: serverHistory.bucketSeconds,
            sensorIndex: depth.sensorIndex,
          }),
        }))
        : displayedIndexed.map(({ probe, originalIndex }) => ({
          id: probe.id,
          name: probe.name,
          color: colors[originalIndex % colors.length],
          width: 2,
          dashed: false,
          data: buildProbeSeriesData(visibleHistory, probe.id, baseChannel, unit, {
            saved, recentCutoff, stride, bucketSeconds: serverHistory.bucketSeconds,
          }),
        }))

    const scrollAnchorMs = isScroll
      ? computeScrollAnchorMs(scrollNowMs, rawEntries.map((entry) => entry.data), scrollFallbackAnchorMs)
      : 0

    const series: LineSeriesOption[] = rawEntries.map((entry, index) => ({
      ...(isScroll ? { id: entry.id, animation: false } : {}),
      name: entry.name,
      type: 'line',
      itemStyle: { color: entry.color },
      lineStyle: {
        color: entry.color,
        width: entry.width,
        ...(entry.dashed ? { type: 'dashed' as const, opacity: 0.9 } : {}),
      },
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
      showSymbol: visibleHistory.length < 3,
      data: isScroll ? toRelativeSeriesData(entry.data, scrollAnchorMs) : entry.data,
    }))

    chart.current?.setOption({
      animation: !isScroll,
      aria: { enabled: true },
      color: colors,
      textStyle: { color: '#d1dbe4' },
      tooltip: isScroll ? {
        trigger: 'axis',
        formatter: (params: unknown) => formatScrollTooltip(params, scrollAnchorMs, unit),
      } : { trigger: 'axis' },
      legend: activeEyeChart
        ? {
          type: 'scroll',
          top: 6,
          data: rawEntries.map((entry) => entry.name),
          textStyle: { color: '#d1dbe4' },
          pageIconColor: '#66e0ca',
          pageIconInactiveColor: '#455462',
          pageTextStyle: { color: '#b1bfcd' },
        }
        : { top: 6, data: rawEntries.map((entry) => entry.name), textStyle: { color: '#d1dbe4' } },
      grid: { left: 60, right: 22, top: 52, bottom: 34 },
      xAxis: isScroll ? {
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
      } : {
        type: 'time',
        min: timeline?.start,
        max: timeline?.end,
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
  }, [
    activeCookOnly, activeEyeChart, activeProfileProbe, effectiveChannel, effectiveMode,
    isSavedTimeline, isShaftProfile, latestFeed, predictionFit, predictionLiveNowMs,
    recentCutoff, saved, scrollFallbackAnchorMs, scrollNowMs,
    selectedWindow.ms, selectedWindow.tickMs, serverHistory.bucketSeconds, stride,
    timeline, unit, visibleHistory,
  ])

  async function handleStartAll() {
    if (!onStartAllOnHeat) return
    setStartingAll(true)
    try {
      await onStartAllOnHeat()
    } finally {
      setStartingAll(false)
    }
  }

  return (
    <section className="history" aria-labelledby={titleId}>
      <div className="history-header">
        <div>
          <h2 id={titleId}>{saved ? "Saved temperatures" : "Recent temperatures"}</h2>
          <p>{subtitle}</p>
        </div>
        <div className="session-controls">
          {!saved && (
            <>
              {eyeChartModesEnabled && (
                <label className="eye-chart-toggle">
                  <input
                    type="checkbox"
                    checked={plotEyeChart}
                    onChange={(event) => setPlotEyeChart(event.target.checked)}
                  />
                  Plot the eye chart
                </label>
              )}
              <label className={`eye-chart-toggle${(effectiveMode === 'prediction' || isShaftProfile) ? ' control-disabled' : ''}`}>
                <input
                  type="checkbox"
                  checked={effectiveMode === 'prediction' ? true : activeCookOnly}
                  disabled={effectiveMode === 'prediction' || isShaftProfile}
                  title={
                    effectiveMode === 'prediction'
                      ? 'Prediction mode always hides probes not marked On heat'
                      : isShaftProfile
                        ? 'Single-probe shaft profile displays the selected probe'
                        : 'Hide idle probes when at least one probe is marked On heat'
                  }
                  onChange={(event) => toggleActiveCookOnly(event.target.checked)}
                />
                Active cook only
              </label>
              <label className={activeEyeChart ? 'control-disabled' : undefined}>
                Mode
                <select
                  value={activeEyeChart ? 'scroll' : mode}
                  disabled={activeEyeChart}
                  title={activeEyeChart ? 'Eye chart forces Scrolling mode' : undefined}
                  onChange={(event) => setMode(event.target.value as ChartMode)}
                >
                  <option value="scroll">Scrolling</option>
                  <option value="prediction">Prediction</option>
                </select>
              </label>
              <label className={effectiveMode === 'prediction' ? 'control-disabled' : undefined}>
                Window
                <select
                  value={windowId}
                  disabled={effectiveMode === 'prediction'}
                  title={effectiveMode === 'prediction' ? 'Window is auto-sized in Prediction mode' : undefined}
                  onChange={(event) => {
                    const nextId = event.target.value as HistoryWindowId
                    setWindowId(nextId)
                    onWindowChange?.(nextId)
                  }}
                >
                  {HISTORY_WINDOWS.map((option) => (
                    <option key={option.id} value={option.id}>{option.label}</option>
                  ))}
                </select>
              </label>
            </>
          )}
          <label className={activeEyeChart ? 'control-disabled' : undefined}>
            Channel
            <select
              value={effectiveChannel}
              disabled={activeEyeChart}
              title={activeEyeChart ? 'All sensors are plotted in Eye chart mode' : undefined}
              onChange={(event) => setChannel(event.target.value as Channel)}
            >
              <option value="food_core">Food core</option>
              <option value="ambient">Ambient</option>
              {probes.length > 0 && (
                <optgroup label="Shaft profile (6 curves)">
                  {probes.map((probe) => (
                    <option key={probe.id} value={`profile:${probe.id}`}>
                      {probe.name} (Core + Shaft 1–4 + Ambient)
                    </option>
                  ))}
                </optgroup>
              )}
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
      {activeEyeChart && eyeChartAmbientReadouts.length > 0 && (
        <ul className="eye-chart-ambient-bar" aria-label="Ambient probe temperatures">
          {eyeChartAmbientReadouts.map((entry) => (
            <li key={entry.probeId}>
              <span
                className="prediction-dot"
                style={{ background: colors[entry.originalIndex % colors.length] }}
                aria-hidden="true"
              />
              <strong>{entry.probeName} Amb:</strong> {entry.tempText}
            </li>
          ))}
          <li className="eye-chart-legend-note">Ambient excluded from Y axis · Bold = core · Dashed = S4</li>
        </ul>
      )}
      {!saved && effectiveMode === 'prediction' && predictionFit && (() => {
        const displayedPredictions = predictionFit.predictions.filter((entry) => (
          entry.startedAtMs !== null
          && (!isShaftProfile || !activeProfileProbe || entry.probeId === activeProfileProbe.id)
        ))
        if (displayedPredictions.length === 0) {
          return (
            <p className="prediction-empty" role="status">
              {isShaftProfile && activeProfileProbe
                ? `${activeProfileProbe.name} is not marked On heat.`
                : 'No probes are marked On heat. Click "On heat" on a probe (or "All on heat now") to display predictions.'}
            </p>
          )
        }
        return (
          <ul className="prediction-summary" aria-label="Prediction readouts">
            {displayedPredictions.map((entry) => {
              const originalIndex = Math.max(0, probes.findIndex((p) => p.id === entry.probeId))
              const color = colors[originalIndex % colors.length]
              const foodBadge = entry.foodType !== 'general' ? ` (${entry.foodLabel})` : ''
              if (effectiveChannel === 'ambient') {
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
        )
      })()}
      <div ref={container} className="temperature-chart" />
    </section>
  )
}

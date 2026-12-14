import { useEffect, useId, useRef, useState } from 'react'
import { LineChart, type LineSeriesOption } from 'echarts/charts'
import {
  AriaComponent, GridComponent, LegendComponent, MarkLineComponent, TooltipComponent,
} from 'echarts/components'
import { init, use, type EChartsType } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import {
  HISTORY_WINDOWS, buildProbeSeriesData, formatHistorySpan, mergeHistoryWindow,
  type HistoryChannel, type HistoryWindowId,
  HISTORY_WINDOW_MS, SCROLL_TICK_MS, computeScrollAnchorMs,
  formatRelativeAxisTick, formatRelativeOffset, toRelativeSeriesData,
} from './history.ts'
import type { Snapshot, Unit } from './telemetry.ts'

use([AriaComponent, GridComponent, LegendComponent, MarkLineComponent, LineChart, TooltipComponent, CanvasRenderer])

type Channel = HistoryChannel
type ChartMode = 'standard' | 'scroll'
type TooltipItem = {
  axisValue?: number | string
  marker?: string
  seriesName?: string
  value?: unknown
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

type Timeline = { start: number; end: number; playhead: number; events: { time: number; label: string }[] }

export default function TemperatureChart({ history, unit, saved = false, timeline }: {
  history: Snapshot[]; unit: Unit; saved?: boolean; timeline?: Timeline
}) {
  const titleId = useId()
  const container = useRef<HTMLDivElement>(null)
  const chart = useRef<EChartsType>(null)
  const [channel, setChannel] = useState<Channel>('food_core')
  const [mode, setMode] = useState<ChartMode>('standard')
  const effectiveMode: ChartMode = saved ? 'standard' : mode
  const previousMode = useRef<ChartMode>(effectiveMode)
  const [windowId, setWindowId] = useState<HistoryWindowId>('10m')
  const [serverHistory, setServerHistory] = useState<{ snapshots: Snapshot[]; bucketSeconds: number }>({
    snapshots: [], bucketSeconds: 2,
  })
  const selectedWindow = HISTORY_WINDOWS.find((option) => option.id === (effectiveMode === 'scroll' ? '10m' : windowId)) ?? HISTORY_WINDOWS[1]
  const latestFeed = history.at(-1)
  const feedKey = latestFeed ? `${latestFeed.source}:${latestFeed.device_id}` : ''

  useEffect(() => {
    if (saved) return
    const controller = new AbortController()
    const seconds = Math.round(selectedWindow.ms / 1000)
    fetch(`/api/v1/telemetry/history?window_seconds=${seconds}`, {
      cache: 'no-store', signal: controller.signal,
    })
      .then((response) => response.ok ? response.json() : null)
      .then((body: { snapshots?: Snapshot[]; bucket_seconds?: number } | null) => {
        if (!controller.signal.aborted && body && Array.isArray(body.snapshots)) {
          setServerHistory({ snapshots: body.snapshots, bucketSeconds: body.bucket_seconds ?? 2 })
        }
      })
      .catch(() => {})
    return () => controller.abort()
  }, [feedKey, saved, selectedWindow.ms])

  const nowMs = Date.now()
  const { snapshots: visibleHistory, stride, recentCutoff } = saved
    ? { snapshots: history, stride: 1, recentCutoff: 0 }
    : mergeHistoryWindow(serverHistory.snapshots, history, selectedWindow.ms, nowMs)

  const validTimestamps = visibleHistory.flatMap((snapshot) => (
    snapshot.readings.some((entry) => entry.sensor_type === channel && entry.quality === 'valid')
      ? [Date.parse(snapshot.observed_at)]
      : []
  ))
  const earliestValid = validTimestamps[0]
  const anchorNow = Math.max(nowMs, validTimestamps.at(-1) ?? 0)
  const sourceLabel = (visibleHistory.at(-1) ?? latestFeed)?.source === 'simulator' ? 'Simulated readings' : 'Probe readings'

  let subtitle = `Saved cook history · ${sourceLabel}`
  if (!saved) {
    if (earliestValid === undefined) {
      subtitle = `No valid readings in the last ${selectedWindow.label} · ${sourceLabel}`
    } else {
      const spanMs = Math.min(selectedWindow.ms, Math.max(0, anchorNow - earliestValid))
      subtitle = spanMs < selectedWindow.ms * 0.9
        ? `Showing last ${formatHistorySpan(spanMs)} (of ${selectedWindow.label} requested) · ${sourceLabel}`
        : `Last ${selectedWindow.label} · ${sourceLabel}`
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

  useEffect(() => {
    const latest = visibleHistory.at(-1) ?? latestFeed
    const rawSeries = (latest?.probes ?? []).map((probe) => ({
      probe,
      data: buildProbeSeriesData(visibleHistory, probe.id, channel, unit, {
        saved, recentCutoff, stride, bucketSeconds: serverHistory.bucketSeconds,
      }),
    }))
    const isScroll = effectiveMode === 'scroll'
    const scrollAnchorMs = isScroll ? computeScrollAnchorMs(Date.now(), rawSeries.map(({ data }) => data)) : 0
    const series: LineSeriesOption[] = rawSeries.map(({ probe, data }, index) => ({
      id: probe.id,
      ...(isScroll ? { animation: false } : {}),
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
      showSymbol: visibleHistory.length < 3,
      data: isScroll ? toRelativeSeriesData(data, scrollAnchorMs) : data,
    }))

    const modeChanged = previousMode.current !== effectiveMode
    previousMode.current = effectiveMode
    const previousLegend = modeChanged ? chart.current?.getOption()?.legend : undefined
    const legendSelection = modeChanged && Array.isArray(previousLegend)
      ? previousLegend[0]?.selected as Record<string, boolean> | undefined
      : undefined

    chart.current?.setOption({
      animation: !isScroll,
      aria: { enabled: true },
      color: colors,
      textStyle: { color: '#d1dbe4' },
      tooltip: isScroll ? {
        trigger: 'axis',
        formatter: (params: unknown) => formatScrollTooltip(params, scrollAnchorMs, unit),
      } : { trigger: 'axis' },
      legend: { textStyle: { color: '#d1dbe4' }, ...(legendSelection ? { selected: legendSelection } : {}) },
      grid: { left: 60, right: 22, top: 52, bottom: 34 },
      xAxis: isScroll ? {
        type: 'value',
        min: -HISTORY_WINDOW_MS,
        max: 0,
        interval: SCROLL_TICK_MS,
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
  }, [channel, effectiveMode, latestFeed, recentCutoff, saved, serverHistory.bucketSeconds, stride, timeline, unit, visibleHistory])

  return (
    <section className="history" aria-labelledby={titleId}>
      <div className="history-header">
        <div>
          <h2 id={titleId}>{saved ? "Saved temperatures" : "Recent temperatures"}</h2>
          <p>{subtitle}</p>
        </div>
        <div className="session-controls">
          {!saved && (
            <label>
              Mode
              <select value={mode} onChange={(event) => setMode(event.target.value as ChartMode)}>
                <option value="standard">Standard</option>
                <option value="scroll">Scrolling (10 minutes)</option>
              </select>
            </label>
          )}
          {!saved && effectiveMode === 'standard' && (
            <label>
              Window
              <select value={windowId} onChange={(event) => setWindowId(event.target.value as HistoryWindowId)}>
                {HISTORY_WINDOWS.map((option) => (
                  <option key={option.id} value={option.id}>{option.label}</option>
                ))}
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
        </div>
      </div>
      <div ref={container} className="temperature-chart" />
    </section>
  )
}

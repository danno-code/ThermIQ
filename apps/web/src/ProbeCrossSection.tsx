import type { RadialCrossSection } from './cookIntelligence.ts'
import { celsiusToDisplay } from './prediction.ts'
import type { Unit } from './telemetry.ts'

function nodeColor(tempC: number | null, inMeat: boolean): string {
  if (tempC === null || !Number.isFinite(tempC)) return '#6e8091'
  if (!inMeat) return '#ff9b54'
  if (tempC >= 80) return '#ffbe76'
  if (tempC >= 60) return '#8de8d6'
  return '#67ddc7'
}

export default function ProbeCrossSection({
  section,
  unit,
}: {
  section: RadialCrossSection
  unit: Unit
}) {
  const width = 320
  const padX = 18
  const innerW = width - padX * 2
  const meatW = Math.max(24, section.boundaryX * innerW)
  const y = 30

  return (
    <div className="cross-section-wrap" aria-label="Probe radial meat cross-section">
      <div className="cross-section-header">
        <span>Thermal cross-section</span>
        <span>~{Math.round(section.meatDepthMm)} mm depth</span>
      </div>
      <svg viewBox={`0 0 ${width} 62`} width="100%" className="cross-section-svg" role="img">
        <defs>
          <linearGradient id="meatFill" x1="0" y1="0" x2="1" y2="0">
            <stop offset="0%" stopColor="#6f3632" stopOpacity="0.88" />
            <stop offset="78%" stopColor="#8c4839" stopOpacity="0.85" />
            <stop offset="100%" stopColor="#4f2a20" stopOpacity="0.92" />
          </linearGradient>
          <linearGradient id="airFill" x1="0" y1="0" x2="1" y2="0">
            <stop offset="0%" stopColor="#ff9b54" stopOpacity="0.22" />
            <stop offset="100%" stopColor="#ff7a3d" stopOpacity="0.08" />
          </linearGradient>
        </defs>
        {/* Meat slab cutaway */}
        <rect x={padX} y={14} width={meatW} height={32} rx={6} fill="url(#meatFill)" stroke="#b67959" strokeWidth={1} />
        {/* Cooker air zone */}
        <rect x={padX + meatW} y={14} width={innerW - meatW} height={32} rx={6} fill="url(#airFill)" stroke="#5c4636" strokeWidth={0.8} strokeDasharray="3 3" />
        {/* Probe shaft */}
        <line x1={padX + 6} y1={y} x2={padX + innerW - 8} y2={y} stroke="#b9c7d6" strokeWidth={3} strokeLinecap="round" />
        {/* Handle cap */}
        <rect x={padX + innerW - 14} y={y - 5} width={14} height={10} rx={3} fill="#2e3d4c" stroke="#66e0ca" strokeWidth={1} />
        {/* Sensor nodes */}
        {section.nodes.map((node) => {
          const cx = padX + node.normalizedX * innerW
          const fill = nodeColor(node.tempC, node.inMeat)
          return (
            <g key={node.id}>
              <circle cx={cx} cy={y} r={node.id === 'core' ? 5.2 : 4} fill={fill} stroke="#121820" strokeWidth={1.2} />
              <text x={cx} y={11} textAnchor="middle" fontSize="8.5" fill="#9eb0c2">{node.label}</text>
              <text x={cx} y={57} textAnchor="middle" fontSize="8.5" fill={node.tempC !== null ? '#edf2f7' : '#6e8091'}>
                {node.tempC !== null ? `${Math.round(celsiusToDisplay(node.tempC, unit))}°` : '—'}
              </text>
            </g>
          )
        })}
      </svg>
    </div>
  )
}

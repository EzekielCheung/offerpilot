/**
 * 计算固定定位下拉面板的位置：
 * - 下方空间不足且上方更宽裕时自动向上弹出
 * - 按可用空间动态限制最大高度，避免被视口底部截断
 */
export interface DropdownPosition {
  placement: 'up' | 'down'
  top?: number
  bottom?: number
  left: number
  width: number
  maxHeight: number
}

export function computeDropdownPosition(
  trigger: HTMLElement,
  preferredMaxHeight = 320
): DropdownPosition {
  const rect = trigger.getBoundingClientRect()
  const margin = 8
  const viewportH = window.innerHeight || document.documentElement.clientHeight || 0
  const viewportW = window.innerWidth || document.documentElement.clientWidth || 0
  const spaceBelow = viewportH - rect.bottom - margin
  const spaceAbove = rect.top - margin
  const openUp = spaceBelow < Math.min(preferredMaxHeight, 180) && spaceAbove > spaceBelow
  const available = openUp ? spaceAbove : spaceBelow
  const maxHeight = Math.max(96, Math.min(preferredMaxHeight, available))
  const width = Math.max(120, Math.min(rect.width, viewportW - margin * 2))
  const left = Math.max(margin, Math.min(rect.left, viewportW - width - margin))

  if (openUp) {
    return {
      placement: 'up',
      bottom: Math.max(margin, viewportH - rect.top + margin),
      left,
      width,
      maxHeight,
    }
  }
  return {
    placement: 'down',
    top: rect.bottom + margin,
    left,
    width,
    maxHeight,
  }
}

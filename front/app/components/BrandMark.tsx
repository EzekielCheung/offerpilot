/**
 * OfferPilot 品牌标识。
 * 双人字箭头 = 「向前推进」，青色渐变对应品牌主色（石墨 + 青绿）。
 * 用 inline SVG 而不是图片，避免额外请求，也保证深浅色下都清晰。
 */
export default function BrandMark({ size = 40 }: { size?: number }) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 48 48"
      fill="none"
      aria-hidden="true"
      className="shrink-0"
    >
      <rect x="0" y="0" width="48" height="48" rx="11" fill="#0D9488" />
      <path
        d="M15 15 L25 24 L15 33"
        stroke="#ECFEFF"
        strokeWidth="4"
        strokeLinejoin="miter"
        strokeLinecap="round"
      />
      <path
        d="M26 15 L36 24 L26 33"
        stroke="#5EEAD4"
        strokeWidth="4"
        strokeLinejoin="miter"
        strokeLinecap="round"
      />
    </svg>
  )
}

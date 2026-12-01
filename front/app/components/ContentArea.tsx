"use client"
import { usePathname } from 'next/navigation'
import { ReactNode, useMemo } from 'react'
import { motion } from 'framer-motion'

export default function ContentArea({ children }: { children: ReactNode }) {
  const pathname = usePathname()

  const accentClass = useMemo(() => {
    switch (pathname) {
      case '/boss':
        return 'accent-teal'
      case '/liepin':
        return 'accent-cyan'
      case '/zhilian':
        return 'accent-emerald'
      default:
        return 'accent-teal'
    }
  }, [pathname])

  return (
    <main className={`flex-1 bg-background dark:bg-[#0E1416] content-bg ${accentClass} min-h-screen`}>
      <motion.div
        key={pathname}
        initial={{ opacity: 0, y: 12 }}
        animate={{ opacity: 1, y: 0 }}
        exit={{ opacity: 0, y: -12 }}
        transition={{ duration: 0.35, ease: "easeInOut" }}
        className="mx-auto w-full max-w-[1200px] px-6 lg:px-10 py-8"
      >
        {children}
      </motion.div>
    </main>
  )
}
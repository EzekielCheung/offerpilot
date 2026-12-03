"use client";

import "./globals.css";
import TopNav from "./components/TopNav";
import ContentArea from "./components/ContentArea";
import DeliveryOverview from "./components/DeliveryOverview";
import { ThemeProvider } from "next-themes";

export default function RootLayout({
  children,
}: Readonly<{
  children: React.ReactNode;
}>) {
  return (
    <html lang="zh-CN" suppressHydrationWarning>
      <head>
        <title>OfferPilot 职航 - 求职自动化控制台</title>
        <meta name="description" content="OfferPilot 职航，多平台求职自动化控制台：统一管理简历投递参数与运行环境" />
        <link rel="icon" href="/icon.svg" type="image/svg+xml" />
      </head>
      <body suppressHydrationWarning className="dark:bg-[#0E1416]">
        <ThemeProvider
          attribute="class"
          defaultTheme="light"
          enableSystem={false}
        >
          <div className="min-h-screen flex flex-col">
            <TopNav />
            <ContentArea>
              <DeliveryOverview />
              {children}
            </ContentArea>
          </div>
        </ThemeProvider>
      </body>
    </html>
  );
}

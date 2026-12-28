import type { Metadata } from "next";
import type { ReactNode } from "react";
import "./globals.css";

export const metadata: Metadata = {
  title: "Jannat — pairing & signaling backend",
  description: "Signaling relay for the Jannat native Android app (Host / Viewer WebRTC pairing).",
};

export default function RootLayout({ children }: { children: ReactNode }) {
  return (
    <html lang="en">
      <body className="bg-black text-emerald-50 antialiased">{children}</body>
    </html>
  );
}

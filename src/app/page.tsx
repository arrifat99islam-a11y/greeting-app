import { sql } from "drizzle-orm";
import { db } from "@/db";

export const dynamic = "force-dynamic";

async function databaseOk(): Promise<boolean> {
  try {
    await db.execute(sql`select 1`);
    return true;
  } catch {
    return false;
  }
}

const endpoints = [
  ["GET", "/api/health", "Backend + PostgreSQL health check"],
  ["POST", "/api/signaling/hello", "Room registration (host) / join (viewer)"],
  ["GET", "/api/signaling/stream", "Per-peer inbox (SSE; WebSocket-compatible frames)"],
  ["POST", "/api/signaling/message", "SDP offer/answer, ICE candidates, commands, status, bye"],
];

export default async function Home() {
  const ok = await databaseOk();
  return (
    <main className="mx-auto flex min-h-screen max-w-2xl flex-col justify-center gap-8 px-6 py-16">
      <header className="space-y-3">
        <p className="text-5xl text-emerald-400">☪</p>
        <h1 className="text-4xl font-bold tracking-wide">Jannat</h1>
        <p className="text-emerald-100/60">
          Signaling and pairing backend for the Jannat native Android app. The phones exchange media
          peer-to-peer over WebRTC; this service only relays the handshake.
        </p>
        <p
          className={`inline-flex items-center gap-2 rounded-full px-3 py-1 text-sm font-semibold ${
            ok ? "bg-emerald-400/10 text-emerald-300" : "bg-red-400/10 text-red-300"
          }`}
        >
          <span className={`h-2 w-2 rounded-full ${ok ? "bg-emerald-400" : "bg-red-400"}`} />
          {ok ? "Database connected" : "Database unreachable"}
        </p>
      </header>

      <section className="space-y-3">
        <h2 className="text-sm font-semibold uppercase tracking-widest text-emerald-100/50">Endpoints</h2>
        <ul className="divide-y divide-emerald-900/50 rounded-2xl border border-emerald-900/60 bg-emerald-950/20">
          {endpoints.map(([method, path, description]) => (
            <li key={path} className="flex flex-col gap-1 px-4 py-3 sm:flex-row sm:items-center sm:gap-4">
              <span className="w-12 font-mono text-xs text-emerald-400">{method}</span>
              <code className="font-mono text-sm">{path}</code>
              <span className="text-sm text-emerald-100/50 sm:ml-auto">{description}</span>
            </li>
          ))}
        </ul>
      </section>
    </main>
  );
}

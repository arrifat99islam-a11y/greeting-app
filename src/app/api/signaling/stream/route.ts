import { sql } from "drizzle-orm";
import { db } from "@/db";
import {
  type MessageRow,
  ensureSchema,
  getRoom,
  isOnline,
  isValidCode,
  isValidPeer,
  json,
  roleOf,
} from "@/lib/signaling";

export const dynamic = "force-dynamic";
export const runtime = "nodejs";
export const maxDuration = 60;

const STREAM_WINDOW_MS = 50_000;
const POLL_INTERVAL_MS = 400;
const TOUCH_INTERVAL_MS = 4_000;
const HEARTBEAT_INTERVAL_MS = 10_000;

const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

/**
 * Server-Sent Events inbox for one peer. Vercel functions cannot terminate WebSocket
 * upgrades, so the client falls back to this stream (plus POST /message) automatically.
 * The stream lives ~50 s and the client immediately resumes with `after=<last id>`.
 */
export async function GET(request: Request) {
  const url = new URL(request.url);
  const room = (url.searchParams.get("room") ?? "").toUpperCase();
  const peerId = url.searchParams.get("peerId");
  const after = Number(url.searchParams.get("after") ?? "0");

  if (!isValidCode(room) || !isValidPeer(peerId)) {
    return json({ ok: false, error: "bad_request" }, 400);
  }

  try {
    await ensureSchema();
    const initial = await getRoom(room);
    if (!initial) return json({ ok: false, error: "room_not_found" }, 404);
    if (!roleOf(initial, peerId)) return json({ ok: false, error: "not_in_room" }, 403);
  } catch (error) {
    console.error("signaling/stream bootstrap failed", error);
    return json({ ok: false, error: "server_error" }, 500);
  }

  const encoder = new TextEncoder();
  let aborted = false;
  request.signal.addEventListener("abort", () => {
    aborted = true;
  });

  const stream = new ReadableStream<Uint8Array>({
    async start(controller) {
      const write = (text: string) => {
        if (!aborted) controller.enqueue(encoder.encode(text));
      };
      const frame = (payload: unknown) => write(`data: ${JSON.stringify(payload)}\n\n`);

      let cursor = Number.isFinite(after) && after > 0 ? after : 0;
      let lastTouch = 0;
      let lastBeat = Date.now();
      let lastPresence = "";
      const deadline = Date.now() + STREAM_WINDOW_MS;

      write("retry: 500\n: connected\n\n");

      try {
        while (!aborted && Date.now() < deadline) {
          const now = Date.now();
          const row = await getRoom(room);
          if (!row) {
            frame({ type: "closed", reason: "room_closed" });
            break;
          }
          const role = roleOf(row, peerId);
          if (!role) {
            frame({ type: "closed", reason: "not_in_room" });
            break;
          }

          if (now - lastTouch >= TOUCH_INTERVAL_MS) {
            lastTouch = now;
            if (role === "host") {
              await db.execute(sql`update rooms set host_seen_at = ${now} where code = ${room}`);
            } else {
              await db.execute(sql`update rooms set viewer_seen_at = ${now} where code = ${room}`);
            }
          }

          const presence = {
            type: "presence",
            hostOnline: role === "host" ? true : isOnline(row.host_seen_at, now),
            viewerOnline: role === "viewer" ? true : isOnline(row.viewer_seen_at, now),
          };
          const presenceKey = `${presence.hostOnline}:${presence.viewerOnline}`;
          if (presenceKey !== lastPresence) {
            lastPresence = presenceKey;
            frame(presence);
          }

          const res = await db.execute<MessageRow>(sql`
            select id, from_peer, kind, payload from signal_messages
            where room = ${room} and to_peer = ${peerId} and id > ${cursor}
            order by id asc limit 200`);
          for (const m of res.rows) {
            cursor = Number(m.id);
            frame({ type: "message", id: cursor, from: m.from_peer, kind: m.kind, payload: m.payload });
          }

          if (Date.now() - lastBeat >= HEARTBEAT_INTERVAL_MS) {
            lastBeat = Date.now();
            write(": hb\n\n");
          }
          await sleep(POLL_INTERVAL_MS);
        }
      } catch (error) {
        console.error("signaling/stream loop failed", error);
        try {
          frame({ type: "error", error: "server_error" });
        } catch {
          // controller already closed
        }
      } finally {
        try {
          controller.close();
        } catch {
          // already closed by client abort
        }
      }
    },
    cancel() {
      aborted = true;
    },
  });

  return new Response(stream, {
    headers: {
      "Content-Type": "text/event-stream; charset=utf-8",
      "Cache-Control": "no-cache, no-transform",
      Connection: "keep-alive",
      "X-Accel-Buffering": "no",
    },
  });
}

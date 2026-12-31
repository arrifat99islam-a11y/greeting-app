import { sql } from "drizzle-orm";
import { db } from "@/db";
import {
  CLIENT_KINDS,
  MAX_PAYLOAD_CHARS,
  counterpart,
  enqueue,
  ensureSchema,
  getRoom,
  isValidCode,
  isValidPeer,
  json,
  roleOf,
} from "@/lib/signaling";

export const dynamic = "force-dynamic";
export const runtime = "nodejs";
export const maxDuration = 30;

/** Relays one signaling message (SDP, ICE, command, status, bye) to the other peer. */
export async function POST(request: Request) {
  let body: Record<string, unknown>;
  try {
    body = (await request.json()) as Record<string, unknown>;
  } catch {
    return json({ ok: false, error: "bad_json" }, 400);
  }

  const room = typeof body.room === "string" ? body.room.toUpperCase() : "";
  const peerId = body.peerId;
  const kind = body.kind;
  const payload = typeof body.payload === "string" ? body.payload : "";

  if (!isValidCode(room) || !isValidPeer(peerId) || typeof kind !== "string" || !CLIENT_KINDS.has(kind)) {
    return json({ ok: false, error: "bad_request" }, 400);
  }
  if (payload.length > MAX_PAYLOAD_CHARS) {
    return json({ ok: false, error: "payload_too_large" }, 413);
  }

  try {
    await ensureSchema();
    const row = await getRoom(room);
    if (!row) return json({ ok: false, error: "room_not_found" }, 404);

    const role = roleOf(row, peerId);
    if (!role) return json({ ok: false, error: "not_in_room" }, 403);

    const target = counterpart(row, role);

    if (kind === "bye") {
      if (target) await enqueue(room, target, peerId, "bye", payload);
      if (role === "host") {
        // Explicit session restart: the old code stops existing.
        await db.execute(sql`delete from rooms where code = ${room}`);
      } else {
        await db.execute(sql`
          update rooms set viewer_peer_id = null, viewer_seen_at = null, paired_at = null
          where code = ${room} and viewer_peer_id = ${peerId}`);
      }
      return json({ ok: true });
    }

    if (!target) return json({ ok: false, error: "no_peer" }, 409);
    const id = await enqueue(room, target, peerId, kind, payload);
    return json({ ok: true, id });
  } catch (error) {
    console.error("signaling/message failed", error);
    return json({ ok: false, error: "server_error" }, 500);
  }
}

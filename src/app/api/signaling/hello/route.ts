import { sql } from "drizzle-orm";
import { db } from "@/db";
import {
  HOST_TAKEOVER_MS,
  enqueue,
  ensureSchema,
  getRoom,
  isOnline,
  isRole,
  isValidCode,
  isValidPeer,
  json,
  purgeOldMessages,
} from "@/lib/signaling";

export const dynamic = "force-dynamic";
export const runtime = "nodejs";
export const maxDuration = 30;

/**
 * Room registration / join.
 *  - host:   creates the room for its permanent code (or reclaims it after a reconnect).
 *  - viewer: joins an existing room; the Host is told to (re)start the WebRTC offer.
 */
export async function POST(request: Request) {
  let body: Record<string, unknown>;
  try {
    body = (await request.json()) as Record<string, unknown>;
  } catch {
    return json({ ok: false, error: "bad_json" }, 400);
  }

  const room = typeof body.room === "string" ? body.room.toUpperCase() : "";
  const peerId = body.peerId;
  const role = body.role;
  if (!isValidCode(room) || !isValidPeer(peerId) || !isRole(role)) {
    return json({ ok: false, error: "bad_request" }, 400);
  }

  try {
    await ensureSchema();
    const now = Date.now();
    const existing = await getRoom(room);

    if (role === "host") {
      if (!existing) {
        await db.execute(sql`
          insert into rooms (code, host_peer_id, host_seen_at, created_at)
          values (${room}, ${peerId}, ${now}, ${now})
          on conflict (code) do nothing`);
      } else if (existing.host_peer_id !== peerId) {
        if (now - Number(existing.host_seen_at) < HOST_TAKEOVER_MS) {
          return json({ ok: false, error: "code_in_use" }, 409);
        }
        await db.execute(sql`
          update rooms set host_peer_id = ${peerId}, host_seen_at = ${now},
            viewer_peer_id = null, viewer_seen_at = null, paired_at = null
          where code = ${room}`);
      } else {
        await db.execute(sql`update rooms set host_seen_at = ${now} where code = ${room}`);
      }
      void purgeOldMessages().catch(() => undefined);
      const fresh = await getRoom(room);
      return json({
        ok: true,
        role,
        room,
        peerId,
        paired: Boolean(fresh?.viewer_peer_id),
        viewerOnline: isOnline(fresh?.viewer_seen_at, now),
        serverTime: now,
      });
    }

    // viewer
    if (!existing) return json({ ok: false, error: "room_not_found" }, 404);

    const previousViewer = existing.viewer_peer_id;
    await db.execute(sql`
      update rooms set viewer_peer_id = ${peerId}, viewer_seen_at = ${now},
        paired_at = coalesce(paired_at, ${now})
      where code = ${room}`);
    if (previousViewer && previousViewer !== peerId) {
      await enqueue(room, previousViewer, peerId, "replaced", "");
    }
    // A (re)joining viewer always starts from a clean inbox.
    await db.execute(sql`delete from signal_messages where room = ${room} and to_peer = ${peerId}`);
    // `fresh:false` = the viewer kept its WebRTC session and only re-opened signaling,
    // so the Host must not tear down and rebuild its peer connection.
    if (body.fresh !== false) {
      await enqueue(room, existing.host_peer_id, peerId, "peer-joined", "");
    }

    return json({
      ok: true,
      role,
      room,
      peerId,
      hostOnline: isOnline(existing.host_seen_at, now),
      serverTime: now,
    });
  } catch (error) {
    console.error("signaling/hello failed", error);
    return json({ ok: false, error: "server_error" }, 500);
  }
}

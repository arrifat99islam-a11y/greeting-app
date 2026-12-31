import { sql } from "drizzle-orm";
import { db } from "@/db";

/** A peer is "online" if its signaling stream touched the room recently. */
export const ONLINE_TTL_MS = 40_000;
/** A different Host may only take over a code after the old one vanished. */
export const HOST_TAKEOVER_MS = 90_000;
export const MESSAGE_TTL_MS = 5 * 60_000;
export const MAX_PAYLOAD_CHARS = 64_000;

export const CLIENT_KINDS = new Set([
  "offer",
  "answer",
  "candidate",
  "command",
  "status",
  "request-offer",
  "bye",
]);

export type Role = "host" | "viewer";

export type RoomRow = {
  code: string;
  host_peer_id: string;
  viewer_peer_id: string | null;
  host_seen_at: string | number;
  viewer_seen_at: string | number | null;
  created_at: string | number;
  paired_at: string | number | null;
};

export type MessageRow = {
  id: string | number;
  from_peer: string;
  kind: string;
  payload: string;
};

const CODE_RE = /^[A-Z0-9]{4,16}$/;
const PEER_RE = /^[A-Za-z0-9_-]{8,64}$/;

export function isValidCode(v: unknown): v is string {
  return typeof v === "string" && CODE_RE.test(v);
}

export function isValidPeer(v: unknown): v is string {
  return typeof v === "string" && PEER_RE.test(v);
}

export function isRole(v: unknown): v is Role {
  return v === "host" || v === "viewer";
}

export function json(body: unknown, status = 200): Response {
  return Response.json(body, {
    status,
    headers: { "Cache-Control": "no-store" },
  });
}

let schemaReady: Promise<void> | null = null;

/** Idempotent self-bootstrap so a fresh Neon database works with zero manual steps. */
export function ensureSchema(): Promise<void> {
  if (!schemaReady) {
    schemaReady = (async () => {
      await db.execute(sql`
        create table if not exists rooms (
          code text primary key,
          host_peer_id text not null,
          viewer_peer_id text,
          host_seen_at bigint not null,
          viewer_seen_at bigint,
          created_at bigint not null,
          paired_at bigint
        )`);
      await db.execute(sql`
        create table if not exists signal_messages (
          id bigserial primary key,
          room text not null,
          to_peer text not null,
          from_peer text not null,
          kind text not null,
          payload text not null default '',
          created_at bigint not null
        )`);
      await db.execute(sql`
        create index if not exists signal_messages_inbox_idx
        on signal_messages (room, to_peer, id)`);
    })().catch((error) => {
      schemaReady = null;
      throw error;
    });
  }
  return schemaReady;
}

export async function getRoom(code: string): Promise<RoomRow | null> {
  const res = await db.execute<RoomRow>(sql`select * from rooms where code = ${code} limit 1`);
  return res.rows[0] ?? null;
}

export function roleOf(room: RoomRow, peerId: string): Role | null {
  if (room.host_peer_id === peerId) return "host";
  if (room.viewer_peer_id === peerId) return "viewer";
  return null;
}

export function counterpart(room: RoomRow, role: Role): string | null {
  return role === "host" ? room.viewer_peer_id : room.host_peer_id;
}

export function isOnline(seen: string | number | null | undefined, now: number): boolean {
  if (seen === null || seen === undefined) return false;
  return now - Number(seen) < ONLINE_TTL_MS;
}

export async function enqueue(
  room: string,
  toPeer: string,
  fromPeer: string,
  kind: string,
  payload: string,
): Promise<number> {
  const now = Date.now();
  const res = await db.execute<{ id: string | number }>(sql`
    insert into signal_messages (room, to_peer, from_peer, kind, payload, created_at)
    values (${room}, ${toPeer}, ${fromPeer}, ${kind}, ${payload}, ${now})
    returning id`);
  return Number(res.rows[0]?.id ?? 0);
}

export async function purgeOldMessages(): Promise<void> {
  const cutoff = Date.now() - MESSAGE_TTL_MS;
  await db.execute(sql`delete from signal_messages where created_at < ${cutoff}`);
}

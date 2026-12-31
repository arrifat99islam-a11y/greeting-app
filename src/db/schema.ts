import { bigint, bigserial, index, pgTable, text } from "drizzle-orm/pg-core";

/**
 * One row per pairing code. The Host owns the row (host_peer_id); at most one
 * Viewer is paired at a time (viewer_peer_id). Timestamps are epoch millis.
 */
export const rooms = pgTable("rooms", {
  code: text("code").primaryKey(),
  hostPeerId: text("host_peer_id").notNull(),
  viewerPeerId: text("viewer_peer_id"),
  hostSeenAt: bigint("host_seen_at", { mode: "number" }).notNull(),
  viewerSeenAt: bigint("viewer_seen_at", { mode: "number" }),
  createdAt: bigint("created_at", { mode: "number" }).notNull(),
  pairedAt: bigint("paired_at", { mode: "number" }),
});

/** Relay queue: SDP offers/answers, ICE candidates, commands and host status. */
export const signalMessages = pgTable(
  "signal_messages",
  {
    id: bigserial("id", { mode: "number" }).primaryKey(),
    room: text("room").notNull(),
    toPeer: text("to_peer").notNull(),
    fromPeer: text("from_peer").notNull(),
    kind: text("kind").notNull(),
    payload: text("payload").notNull().default(""),
    createdAt: bigint("created_at", { mode: "number" }).notNull(),
  },
  (t) => [index("signal_messages_inbox_idx").on(t.room, t.toPeer, t.id)],
);

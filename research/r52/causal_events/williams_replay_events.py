"""Exchange-free durable event journal for historical/synthetic causal examination.

A source sequence is meaningful only within one declared replay stream. No
exchange adapter, order submission, trade sizing or live admission is provided.
The caller must supply a trustworthy complete source watermark; OHLC touches
and arrival order never establish an exchange trigger or fill.
"""
from __future__ import annotations

from dataclasses import asdict, dataclass
import hashlib
import json
import sqlite3
from typing import Iterable

KINDS = frozenset({"FORMED", "CONFIRMED", "ADMITTED", "ARMED", "LOCAL_TOUCH",
                   "TRIGGER_CONFIRMED", "FILL_PARTIAL", "FILL_FULL",
                   "CANCEL_CONFIRMED", "EXPIRED", "INVALIDATED"})

@dataclass(frozen=True)
class ReplayEvent:
    event_id: str
    sequence: int | None
    candidate_id: str
    kind: str
    side: str = ""
    family: str = ""

    def encoded(self) -> str:
        if not self.event_id or not self.candidate_id or self.kind not in KINDS:
            raise ValueError("invalid event identity or kind")
        if self.sequence is not None and (type(self.sequence) is not int or self.sequence < 1):
            raise ValueError("invalid source sequence")
        if self.kind == "FORMED":
            if self.side not in {"LONG", "SHORT"} or self.family not in {"WM1", "WM2", "WM3"}:
                raise ValueError("invalid candidate identity")
        elif self.side or self.family:
            raise ValueError("candidate identity is fixed at formation")
        return json.dumps(asdict(self), sort_keys=True, separators=(",", ":"), allow_nan=False)


class ReplayEventJournal:
    """Use a caller-owned SQLite connection for isolated historical evidence.

    The writer transaction is short and covers the whole batch. Duplicate
    delivery is idempotent, but the same ID with different bytes rolls back.
    Evaluation reads a consistent snapshot; no order is submitted by this class.
    """
    def __init__(self, conn: sqlite3.Connection):
        self.conn = conn
        if conn.in_transaction:
            raise ValueError("journal requires an idle replay connection")
        conn.execute("""CREATE TABLE IF NOT EXISTS replay_causal_events(
            stream TEXT NOT NULL, event_id TEXT NOT NULL, source_sequence INTEGER,
            payload TEXT NOT NULL, digest TEXT NOT NULL, PRIMARY KEY(stream,event_id))""")
        conn.commit()

    def append(self, stream: str, events: Iterable[ReplayEvent]) -> int:
        if not stream:
            raise ValueError("stream identity is required")
        batch = [(e.event_id, e.sequence, e.encoded()) for e in events]
        inserted = 0
        self.conn.execute("BEGIN IMMEDIATE")
        try:
            for eid, sequence, payload in batch:
                digest = hashlib.sha256(payload.encode()).hexdigest()
                row = self.conn.execute(
                    "SELECT source_sequence,payload,digest FROM replay_causal_events WHERE stream=? AND event_id=?",
                    (stream, eid)).fetchone()
                if row is not None:
                    if tuple(row) != (sequence, payload, digest):
                        raise ValueError("event identity conflict")
                    continue
                self.conn.execute("INSERT INTO replay_causal_events VALUES(?,?,?,?,?)",
                                  (stream, eid, sequence, payload, digest))
                inserted += 1
            self.conn.commit()
            return inserted
        except BaseException:
            self.conn.rollback()
            raise

    def evaluate(self, stream: str, *, complete_through: int | None) -> dict:
        """Classify one frozen causal prefix, never infer missing ordering.

        Sequences must be contiguous from 1 through a caller-certified watermark.
        Unknown sequence or two distinct events at one sequence are ambiguous.
        A trigger is separate from confirmed fill and does not create ownership.
        """
        if complete_through is None:
            return {"status": "AMBIGUOUS", "reason": "WATERMARK_UNKNOWN"}
        if type(complete_through) is not int or complete_through < 1:
            raise ValueError("invalid watermark")
        rows = self.conn.execute(
            "SELECT event_id,source_sequence,payload,digest FROM replay_causal_events "
            "WHERE stream=? AND (source_sequence IS NULL OR source_sequence<=?)",
            (stream,complete_through)).fetchall()
        events = []
        for eid, sequence, payload, digest in rows:
            if hashlib.sha256(payload.encode()).hexdigest() != digest:
                return {"status": "CORRUPT", "reason": "DIGEST_MISMATCH"}
            try:
                e = ReplayEvent(**json.loads(payload))
                if e.encoded() != payload or e.sequence != sequence or e.event_id != eid:
                    raise ValueError("noncanonical event")
            except (TypeError, ValueError):
                return {"status": "CORRUPT", "reason": "INVALID_EVENT"}
            if e.sequence is None:
                return {"status": "AMBIGUOUS", "reason": "SOURCE_SEQUENCE_UNKNOWN"}
            if e.sequence <= complete_through:
                events.append(e)
        events.sort(key=lambda e: e.sequence)
        if len(events) != complete_through or any(e.sequence != i for i, e in enumerate(events, 1)):
            return {"status": "AMBIGUOUS", "reason": "SOURCE_GAP_OR_TIE"}

        registry = {}
        first = None
        owner = None
        transitions = {"CONFIRMED": ("FORMED", "CONFIRMED"),
                       "ADMITTED": ("CONFIRMED", "ADMITTED"),
                       "ARMED": ("ADMITTED", "ARMED"),
                       "TRIGGER_CONFIRMED": ("ARMED", "TRIGGERED")}
        for e in events:
            cid, kind = e.candidate_id, e.kind
            row = registry.get(cid)
            if kind == "FORMED":
                if row is not None:
                    return {"status": "INVALID_SEQUENCE", "reason": "DUPLICATE_FORMATION", "event": e.event_id}
                registry[cid] = {"side": e.side, "family": e.family, "state": "FORMED",
                                 "last_sequence": e.sequence, "fill": "NONE"}
                continue
            if row is None:
                return {"status": "INVALID_SEQUENCE", "reason": "CANDIDATE_UNKNOWN", "event": e.event_id}
            state = row["state"]
            if kind in transitions:
                old, new = transitions[kind]
                if state != old:
                    return {"status": "INVALID_SEQUENCE", "reason": "ILLEGAL_TRANSITION", "event": e.event_id}
                row["state"] = new
                if kind == "TRIGGER_CONFIRMED" and first is None:
                    first = cid
            elif kind in {"FILL_PARTIAL", "FILL_FULL"}:
                if state not in {"TRIGGERED", "PARTIAL"}:
                    return {"status": "INVALID_SEQUENCE", "reason": "FILL_WITHOUT_CONFIRMED_TRIGGER", "event": e.event_id}
                if owner is not None and owner != cid:
                    return {"status": "CONFLICT", "reason": "MULTIPLE_CONFIRMED_FILL_OWNERS",
                            "first_trigger": first, "owner": owner, "conflicting_candidate": cid}
                owner = cid
                row["fill"] = "FULL" if kind == "FILL_FULL" else "PARTIAL"
                row["state"] = row["fill"]
            elif kind in {"CANCEL_CONFIRMED", "EXPIRED", "INVALIDATED"}:
                if state not in {"FORMED", "CONFIRMED", "ADMITTED", "ARMED", "TRIGGERED", "PARTIAL"}:
                    return {"status": "INVALID_SEQUENCE", "reason": "ILLEGAL_TERMINAL_TRANSITION", "event": e.event_id}
                # A confirmed partial fill survives cancellation of its remainder.
                row["state"] = kind
            elif kind == "LOCAL_TOUCH":
                pass  # diagnostic only, never advances to a trigger or fill
            row["last_sequence"] = e.sequence
        return {"status": "KNOWN", "through": complete_through, "first_trigger": first,
                "first_direction": registry[first]["side"] if first else None,
                "owner": owner, "registry": registry}

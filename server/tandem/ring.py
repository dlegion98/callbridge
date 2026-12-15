"""Ring sync: relays RingConn health records between the Fold (Health Connect) and the iPhone (Apple Health).

Each phone pushes the records RingConn wrote on it and pulls the ones the *other* phone pushed.
Records are keyed by a stable uid, so re-sending is harmless; `seq` only moves when a record changes.

Over the WebSocket (see server.py). Connect with {"type":"auth","token":...,"ring":"fold"|"iphone"};
  {"type":"ring_push","req":1,"records":[...]}  -> {"type":"ring_pushed","req":1,"received":n,"changed":n}
  {"type":"ring_pull","req":2,"since":0}        -> {"type":"ring_records","req":2,"records":[...],"cursor":n,"more":bool}
Record: {"uid","type","start_ms","end_ms","value"?,"stage"?,"session"?}
"""
from __future__ import annotations

import sqlite3
import threading
from pathlib import Path

TYPES = {
    "heart_rate", "resting_heart_rate", "spo2", "respiratory_rate",  # instant values
    "hrv_rmssd",   # Health Connect only
    "hrv_sdnn",    # Apple Health only
    "steps", "active_energy",                                        # intervals
    "sleep_stage",                                                   # interval + stage + session
    "distance",          # metres, interval
    "body_temperature",  # °C, instant
    "workout",           # interval; stage = activity (running, walking, ...), value = kcal if known
}
ACTIVITIES = {"walking", "running", "cycling", "swimming", "hiking", "yoga", "strength", "hiit",
              "elliptical", "rowing", "dance", "other"}
STAGES = {"awake", "light", "deep", "rem", "asleep", "in_bed"}
PULL_LIMIT = 500


class RingStore:
    def __init__(self, path: Path):
        path.parent.mkdir(parents=True, exist_ok=True)
        self.db = sqlite3.connect(path, check_same_thread=False)
        self.db.row_factory = sqlite3.Row
        self.lock = threading.Lock()
        with self.db:
            self.db.execute(
                """CREATE TABLE IF NOT EXISTS ring_records (
                    uid TEXT PRIMARY KEY, device TEXT NOT NULL, type TEXT NOT NULL,
                    start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL,
                    value REAL, stage TEXT, session TEXT, seq INTEGER NOT NULL)"""
            )
            self.db.execute("CREATE INDEX IF NOT EXISTS ring_seq ON ring_records(seq)")

    @staticmethod
    def _clean(r: dict) -> tuple:
        uid, typ = str(r.get("uid", ""))[:200], r.get("type")
        if not uid or typ not in TYPES:
            raise ValueError(f"bad ring record {uid!r} type {typ!r}")
        start, end = int(r["start_ms"]), int(r["end_ms"])
        if end < start:
            raise ValueError(f"ring record {uid}: end before start")
        value = None if r.get("value") is None else float(r["value"])
        stage, session = r.get("stage"), r.get("session")
        if typ == "sleep_stage" and (stage not in STAGES or not session):
            raise ValueError(f"sleep_stage {uid} needs stage and session")
        if typ == "workout" and stage not in ACTIVITIES:
            stage = "other"
        return uid, typ, start, end, value, stage, None if session is None else str(session)[:200]

    def push(self, device: str, records: list[dict]) -> dict:
        rows = [self._clean(r) for r in records]          # validate everything before writing
        changed = 0
        with self.lock, self.db:
            seq = self.db.execute("SELECT COALESCE(MAX(seq), 0) FROM ring_records").fetchone()[0]
            for uid, typ, start, end, value, stage, session in rows:
                cur = self.db.execute(
                    """INSERT INTO ring_records (uid, device, type, start_ms, end_ms, value, stage, session, seq)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                       ON CONFLICT(uid) DO UPDATE SET
                         start_ms=excluded.start_ms, end_ms=excluded.end_ms, value=excluded.value,
                         stage=excluded.stage, session=excluded.session, seq=excluded.seq
                       WHERE ring_records.start_ms IS NOT excluded.start_ms
                          OR ring_records.end_ms IS NOT excluded.end_ms
                          OR ring_records.value IS NOT excluded.value
                          OR ring_records.stage IS NOT excluded.stage
                          OR ring_records.session IS NOT excluded.session""",
                    (uid, device, typ, start, end, value, stage, session, seq + 1),
                )
                if cur.rowcount:
                    seq += 1
                    changed += 1
        return {"received": len(rows), "changed": changed}

    def pull(self, device: str, since: int, limit: int = PULL_LIMIT) -> dict:
        with self.lock:
            head = self.db.execute("SELECT COALESCE(MAX(seq), 0) FROM ring_records").fetchone()[0]
            rows = self.db.execute(
                """SELECT uid, type, start_ms, end_ms, value, stage, session, seq FROM ring_records
                   WHERE seq > ? AND device != ? ORDER BY seq LIMIT ?""",
                (int(since), device, limit),
            ).fetchall()
        records = [{k: r[k] for k in r.keys() if k != "seq" and r[k] is not None} for r in rows]
        last = rows[-1]["seq"] if rows else int(since)
        more = len(rows) == limit
        return {"records": records, "cursor": last if more else max(head, last, int(since)), "more": more}

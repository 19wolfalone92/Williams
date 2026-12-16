import os
import json, sqlite3, threading, math
from functools import wraps
from pathlib import Path
from datetime import datetime, timezone
from contextlib import contextmanager
from decimal import Decimal, localcontext


def _db_locked(method):
    @wraps(method)
    def wrapped(self, *args, **kwargs):
        with self._transaction_lock:
            return method(self, *args, **kwargs)
    return wrapped


class DispatchEvidenceConflict(RuntimeError):
    """The local dispatch authority is no longer provable; retain the obligation."""


class Database:
    SCHEMA_VERSION = 8

    def __init__(self, path=None):
        path = path or os.getenv('WILLIAMS_DB_PATH') or 'data/trader.sqlite3'
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._transaction_lock = threading.RLock()
        self.conn = sqlite3.connect(path, check_same_thread=False, timeout=20)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute('PRAGMA busy_timeout=20000')
        self.conn.execute('PRAGMA journal_mode=WAL')
        # A committed risk reservation is a safety boundary before exchange POST.
        self.conn.execute('PRAGMA synchronous=FULL')
        self._transaction_active = False
        self._campaign_revision_undo = []
        self.init()

    @contextmanager
    def transaction(self):
        """Serialize a durable read/modify/write transaction across threads and processes."""
        with self._transaction_lock:
            if self._transaction_active:
                yield self
                return

            self._transaction_active = True
            self._campaign_revision_undo = []
            try:
                # Reserve SQLite's writer lock before reading shared portfolio exposure.
                self.conn.execute('BEGIN IMMEDIATE')
                yield self
                self.conn.commit()
            except BaseException:
                self.conn.rollback()
                # A rolled-back CAS must not leave the caller carrying a revision
                # which was never committed to the database.
                for campaign, previous in reversed(self._campaign_revision_undo):
                    if isinstance(campaign, dict):
                        if previous is None:
                            campaign.pop("state_revision", None)
                        else:
                            campaign["state_revision"] = previous
                    else:
                        campaign.state_revision = previous
                raise
            finally:
                self._campaign_revision_undo = []
                self._transaction_active = False

    def init(self):
        self.conn.executescript('''
        CREATE TABLE IF NOT EXISTS bot_state(
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS candles(
            symbol TEXT NOT NULL,
            interval TEXT NOT NULL,
            open_time TEXT NOT NULL,
            open REAL,
            high REAL,
            low REAL,
            close REAL,
            volume REAL,
            PRIMARY KEY(symbol,interval,open_time)
        );
        CREATE TABLE IF NOT EXISTS orders(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            symbol TEXT,
            side TEXT,
            type TEXT,
            order_id TEXT,
            order_list_id TEXT,
            client_order_id TEXT,
            status TEXT,
            price REAL,
            stop_price REAL,
            quantity REAL,
            raw_json TEXT
        );
        CREATE TABLE IF NOT EXISTS trades(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            entry_time TEXT,
            exit_time TEXT,
            symbol TEXT,
            side TEXT,
            entry_price REAL,
            exit_price REAL,
            quantity REAL,
            pnl REAL,
            pnl_pct REAL,
            reason TEXT,
            entry_order_id TEXT,
            exit_order_list_id TEXT,
            fees REAL DEFAULT 0
        );
        CREATE TABLE IF NOT EXISTS events(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            level TEXT,
            event TEXT,
            message TEXT,
            raw_json TEXT
        );
        CREATE TABLE IF NOT EXISTS trade_journal(
            trade_id INTEGER PRIMARY KEY,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            entry_context_json TEXT,
            exit_context_json TEXT,
            mfe_pct REAL,
            mae_pct REAL,
            duration_seconds REAL,
            diagnosis TEXT,
            diagnosis_detail_json TEXT
        );
        CREATE TABLE IF NOT EXISTS market_context(
            symbol TEXT NOT NULL,
            interval TEXT NOT NULL,
            version INTEGER NOT NULL,
            candle_close_time_ms INTEGER NOT NULL,
            context_json TEXT NOT NULL,
            updated_at TEXT DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY(symbol, interval)
        );
        CREATE TABLE IF NOT EXISTS wave_state(
            symbol TEXT NOT NULL,
            side TEXT NOT NULL,
            phase TEXT NOT NULL,
            state_json TEXT NOT NULL,
            updated_at TEXT DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY(symbol, side)
        );
        CREATE TABLE IF NOT EXISTS execution_intents(
            intent_id TEXT PRIMARY KEY,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            symbol TEXT NOT NULL,
            side TEXT NOT NULL,
            order_type TEXT NOT NULL,
            purpose TEXT NOT NULL,
            required_context_versions_json TEXT NOT NULL,
            hypothesis_id TEXT,
            invalidation_level REAL,
            status TEXT NOT NULL,
            reason TEXT,
            client_order_id TEXT
        );
        CREATE TABLE IF NOT EXISTS execution_events(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            intent_id TEXT,
            event TEXT NOT NULL,
            payload_json TEXT
        );
        CREATE TABLE IF NOT EXISTS campaigns(
            campaign_id TEXT PRIMARY KEY,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            updated_at TEXT DEFAULT CURRENT_TIMESTAMP,
            symbol TEXT NOT NULL,
            side TEXT NOT NULL,
            execution_timeframe TEXT NOT NULL,
            state TEXT NOT NULL,
            origin_signal_id TEXT,
            current_signal_id TEXT,
            current_signal_type TEXT,
            position_qty REAL DEFAULT 0,
            average_entry_price REAL DEFAULT 0,
            initial_stop_price REAL DEFAULT 0,
            current_stop_price REAL DEFAULT 0,
            structural_stop_source TEXT,
            additions INTEGER DEFAULT 0,
            tranche_index INTEGER DEFAULT 0,
            realized_pnl_quote REAL DEFAULT 0,
            unrealized_pnl_quote REAL DEFAULT 0,
            open_risk_quote REAL DEFAULT 0,
            pending_risk_quote REAL DEFAULT 0,
            capital_reserved_quote REAL DEFAULT 0,
            wave_context_json TEXT,
            health TEXT DEFAULT 'GREEN',
            next_action TEXT DEFAULT 'WAIT',
            reconciliation_state TEXT DEFAULT 'CLEAN',
            exit_reason TEXT,
            tags_json TEXT,
            state_revision INTEGER NOT NULL DEFAULT 1
        );
        CREATE TABLE IF NOT EXISTS campaign_signals(
            signal_id TEXT PRIMARY KEY,
            campaign_id TEXT NOT NULL,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            symbol TEXT NOT NULL,
            side TEXT NOT NULL,
            signal_type TEXT NOT NULL,
            role TEXT NOT NULL,
            timeframe TEXT NOT NULL,
            signal_bar_time_ms INTEGER NOT NULL,
            trigger_price REAL NOT NULL,
            protective_reference REAL NOT NULL,
            invalidation_price REAL DEFAULT 0,
            teeth_at_detection REAL DEFAULT 0,
            angulation_score REAL DEFAULT 0,
            wave_confidence REAL DEFAULT 0,
            wave_exhaustion_risk REAL DEFAULT 0,
            htf_confirmed INTEGER DEFAULT 0,
            state TEXT NOT NULL,
            source_candle_index INTEGER DEFAULT -1,
            expires_at_ms INTEGER DEFAULT 0,
            context_versions_json TEXT,
            reason TEXT,
            supersedes_signal_id TEXT
        );
        CREATE TABLE IF NOT EXISTS campaign_orders(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            campaign_id TEXT NOT NULL,
            signal_id TEXT,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            symbol TEXT NOT NULL,
            side TEXT NOT NULL,
            purpose TEXT NOT NULL,
            order_type TEXT NOT NULL,
            order_id TEXT,
            order_list_id TEXT,
            client_order_id TEXT,
            status TEXT,
            price REAL DEFAULT 0,
            stop_price REAL DEFAULT 0,
            quantity REAL DEFAULT 0,
            risk_quote REAL DEFAULT 0,
            capital_reserved_quote REAL DEFAULT 0,
            raw_json TEXT
        );
        CREATE TABLE IF NOT EXISTS campaign_fills(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            campaign_id TEXT NOT NULL,
            order_id TEXT,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            symbol TEXT NOT NULL,
            side TEXT NOT NULL,
            quantity REAL NOT NULL,
            price REAL NOT NULL,
            quote_quantity REAL DEFAULT 0,
            fee_quote REAL DEFAULT 0,
            commission_base REAL DEFAULT 0,
            commission_asset TEXT,
            raw_json TEXT
        );
        CREATE TABLE IF NOT EXISTS entry_financial_trades(
            account_id TEXT NOT NULL, symbol TEXT NOT NULL, trade_id TEXT NOT NULL,
            campaign_id TEXT NOT NULL, client_id TEXT NOT NULL, order_id TEXT NOT NULL,
            payload_json TEXT NOT NULL, PRIMARY KEY(account_id,symbol,trade_id)
        );
        CREATE INDEX IF NOT EXISTS idx_entry_financial_owner
            ON entry_financial_trades(campaign_id,client_id);
        CREATE TABLE IF NOT EXISTS entry_financial_state(
            campaign_id TEXT NOT NULL, client_id TEXT NOT NULL, account_id TEXT NOT NULL,
            receipt_json TEXT NOT NULL, reason TEXT NOT NULL, proof_json TEXT NOT NULL,
            PRIMARY KEY(campaign_id,client_id)
        );
        CREATE TABLE IF NOT EXISTS account_income_postings(
            account_id TEXT NOT NULL, income_type TEXT NOT NULL, tran_id TEXT NOT NULL,
            event_ms INTEGER NOT NULL, payload_json TEXT NOT NULL,
            PRIMARY KEY(account_id,income_type,tran_id)
        );
        CREATE INDEX IF NOT EXISTS idx_account_income_time ON account_income_postings(account_id,event_ms);
        CREATE TABLE IF NOT EXISTS account_income_windows(
            account_id TEXT NOT NULL, start_ms INTEGER NOT NULL,end_ms INTEGER NOT NULL,reason TEXT NOT NULL,
            PRIMARY KEY(account_id,start_ms)
        );
        CREATE TABLE IF NOT EXISTS account_wallet_reconciliation(
            account_id TEXT NOT NULL, day_start_ms INTEGER NOT NULL,
            end_ms INTEGER NOT NULL, proof_json TEXT NOT NULL, reason TEXT NOT NULL,
            PRIMARY KEY(account_id,day_start_ms)
        );
        CREATE TABLE IF NOT EXISTS account_wallet_reconciliation_events(
            account_id TEXT NOT NULL,day_start_ms INTEGER NOT NULL,end_ms INTEGER NOT NULL,
            proof_json TEXT NOT NULL,reason TEXT NOT NULL,
            PRIMARY KEY(account_id,day_start_ms,end_ms,proof_json,reason)
        );
        CREATE TABLE IF NOT EXISTS account_income_anomalies(
            account_id TEXT NOT NULL,start_ms INTEGER NOT NULL,end_ms INTEGER NOT NULL,reason TEXT NOT NULL,raw_json TEXT NOT NULL,
            PRIMARY KEY(account_id,start_ms,end_ms,reason,raw_json)
        );
        CREATE TABLE IF NOT EXISTS exit_financial_state(
            campaign_id TEXT NOT NULL, client_id TEXT NOT NULL, account_id TEXT NOT NULL,
            receipt_json TEXT NOT NULL, reason TEXT NOT NULL, proof_json TEXT NOT NULL,
            applied INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(campaign_id,client_id)
        );
        CREATE TABLE IF NOT EXISTS retired_entry_orders(
            campaign_id TEXT NOT NULL, client_id TEXT NOT NULL, account_id TEXT NOT NULL,
            symbol TEXT NOT NULL, side TEXT NOT NULL, receipt_json TEXT NOT NULL,
            PRIMARY KEY(campaign_id,client_id), UNIQUE(symbol,client_id)
        );
        CREATE TABLE IF NOT EXISTS retired_financial_rechecks(
            kind TEXT NOT NULL, campaign_id TEXT NOT NULL, client_id TEXT NOT NULL,
            account_id TEXT NOT NULL, symbol TEXT NOT NULL, retired_at_ms INTEGER NOT NULL,
            next_due_ms INTEGER NOT NULL, monitor_until_ms INTEGER NOT NULL,
            lease_token TEXT NOT NULL DEFAULT '', lease_until_ms INTEGER NOT NULL DEFAULT 0,
            reason TEXT NOT NULL DEFAULT '', last_checked_ms INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(kind,campaign_id,client_id)
        );
        CREATE INDEX IF NOT EXISTS idx_retired_financial_due
            ON retired_financial_rechecks(next_due_ms,lease_until_ms);
        CREATE TABLE IF NOT EXISTS campaign_events(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            campaign_id TEXT NOT NULL,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            event TEXT NOT NULL,
            level TEXT DEFAULT 'INFO',
            signal_id TEXT,
            order_id TEXT,
            reason TEXT,
            payload_json TEXT
        );
        CREATE INDEX IF NOT EXISTS idx_trade_journal_diagnosis
            ON trade_journal(diagnosis);
        CREATE INDEX IF NOT EXISTS idx_trades_open_symbol
            ON trades(symbol, exit_time);
        CREATE INDEX IF NOT EXISTS idx_orders_symbol_list
            ON orders(symbol, order_list_id);
        CREATE INDEX IF NOT EXISTS idx_campaigns_symbol_state
            ON campaigns(symbol, state);
        CREATE INDEX IF NOT EXISTS idx_campaign_signals_campaign_state
            ON campaign_signals(campaign_id, state);
        CREATE INDEX IF NOT EXISTS idx_campaign_orders_campaign
            ON campaign_orders(campaign_id, status);
        CREATE INDEX IF NOT EXISTS idx_campaign_fills_campaign
            ON campaign_fills(campaign_id);
        CREATE INDEX IF NOT EXISTS idx_campaign_events_campaign
            ON campaign_events(campaign_id, id);
        ''')
        # SQLite ALTER statements outside a transaction may auto-commit.
        # Serialize column inspection, all legacy ALTERs and the schema marker
        # in one writer transaction. The preceding CREATE IF NOT EXISTS script
        # is independently idempotent and does not infer financial obligations.
        with self.transaction():
            self._migrate_trade_columns()
            columns = {row["name"] for row in self.conn.execute("PRAGMA table_info(campaigns)")}
            if "state_revision" not in columns:
                self.conn.execute(
                    "ALTER TABLE campaigns ADD COLUMN state_revision INTEGER NOT NULL DEFAULT 1"
                )
            self.state_set('schema_version', self.SCHEMA_VERSION)
            self.state_set('position_state', self.state_get('position_state', 'FLAT'))

    @_db_locked
    def _migrate_trade_columns(self):
        columns = {
            row['name']
            for row in self.conn.execute('PRAGMA table_info(trades)').fetchall()
        }
        additions = {
            'entry_client_order_id': 'TEXT',
            'exit_order_list_client_id': 'TEXT',
            'stop_price': 'REAL',
            'take_profit_price': 'REAL',
            'risk_pct': 'REAL',
            'updated_at': 'TEXT',
        }
        for name, sql_type in additions.items():
            if name not in columns:
                self.conn.execute(
                    f'ALTER TABLE trades ADD COLUMN {name} {sql_type}'
                )

    @_db_locked
    def state_get(self, key, default=None):
        r = self.conn.execute(
            'SELECT value FROM bot_state WHERE key=?',
            (key,)
        ).fetchone()
        return default if r is None else r['value']

    @_db_locked
    def state_set(self, key, value):
        self.conn.execute(
            'INSERT INTO bot_state(key,value) VALUES(?,?) '
            'ON CONFLICT(key) DO UPDATE SET value=excluded.value',
            (key, str(value))
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def try_claim_state(self, key, value) -> bool:
        """Atomically create a state key only if it does not already exist.

        Used for durable entry intents: concurrent execution loops/processes
        may both observe FLAT, but only one can successfully claim the
        pending-entry key in SQLite.
        """
        cur = self.conn.execute(
            'INSERT OR IGNORE INTO bot_state(key,value) VALUES(?,?)',
            (str(key), str(value)),
        )
        if not self._transaction_active:
            self.conn.commit()
        return cur.rowcount == 1

    @_db_locked
    def state_delete(self, key):
        self.conn.execute(
            'DELETE FROM bot_state WHERE key=?',
            (key,)
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def prepare_campaign_intent(self, intent, campaign, *, trigger_price):
        """Persist the exact new-risk intent in the already-open reservation transaction.

        PREPARED proves no admission started; DISPATCHING/AMBIGUOUS require
        reconciliation, never an automatic POST retry. The event is a durable
        audit record, not a second order queue or an exchange acknowledgment.
        """
        from dataclasses import asdict
        import hashlib
        if not self._transaction_active or intent.purpose not in {"CAMPAIGN_ENTRY","CAMPAIGN_ADD_ON"}:
            raise RuntimeError("OUTBOX_REQUIRES_RESERVATION_TRANSACTION")
        row = self.get_campaign(intent.campaign_id)
        if (row is None or row["state_revision"] != campaign.state_revision
                or row["symbol"] != intent.symbol or row["side"] != intent.side
                or json.loads(row["tags_json"] or "{}").get("pending_order_client_id") != intent.client_order_id
                or row["pending_risk_quote"] != float(intent.risk_quote)):
            raise RuntimeError("OUTBOX_RESERVATION_MISMATCH")
        payload = {"schema": "CAMPAIGN_INTENT_V1", "intent": asdict(intent),
                   "campaign_revision": campaign.state_revision, "trigger_price": str(trigger_price)}
        raw = json.dumps(payload, sort_keys=True, separators=(",", ":"), allow_nan=False)
        if self.save_execution_intent(intent,"PREPARED") is not True:
            raise RuntimeError("OUTBOX_INTENT_ID_CONFLICT")
        self.save_execution_event(intent.intent_id,"OUTBOX_PREPARED",
            {"payload": raw, "sha256": hashlib.sha256(raw.encode("utf-8")).hexdigest()})

    @_db_locked
    def claim_expired_undispatched_campaign_intent(self, campaign, client_id, now_ms):
        """CAS-retire a proven pre-POST intent in the owner's transaction.

        Legacy PENDING, DISPATCHING/AMBIGUOUS, changed revisions or corrupt
        receipts prove nothing. Caller retires the reserve in this transaction.
        """
        from execution_barrier import OrderIntent
        import hashlib
        if not self._transaction_active:
            raise RuntimeError("OUTBOX_RECOVERY_REQUIRES_TRANSACTION")
        if (self.state_get("entry_fill_audit:"+campaign.symbol) is not None or
                self.state_get("entry_fill_conflict:"+campaign.symbol) is not None):
            return None
        rows=self.conn.execute(
            "SELECT * FROM execution_intents WHERE client_order_id=? AND symbol=? "
            "AND purpose IN ('CAMPAIGN_ENTRY','CAMPAIGN_ADD_ON')",
            (client_id,campaign.symbol)).fetchall()
        if len(rows)!=1 or rows[0]["status"] not in {"PREPARED","PENDING"}:
            return None
        row=rows[0]
        events=self.conn.execute(
            "SELECT payload_json FROM execution_events WHERE intent_id=? AND event='OUTBOX_PREPARED'",
            (row["intent_id"],)).fetchall()
        if len(events)!=1:return None
        try:
            event=json.loads(events[0]["payload_json"]);raw=event["payload"]
            if hashlib.sha256(raw.encode("utf-8")).hexdigest()!=event["sha256"]:return None
            receipt=json.loads(raw)
            if receipt["schema"]!="CAMPAIGN_INTENT_V1":return None
            intent=OrderIntent(**receipt["intent"])
            if (intent.intent_id!=row["intent_id"] or intent.client_order_id!=client_id
                or intent.campaign_id!=campaign.campaign_id or intent.symbol!=campaign.symbol
                or intent.side!=campaign.side or intent.purpose!=row["purpose"]
                or intent.signal_id!=campaign.current_signal_id
                or type(intent.created_at_ms) is not int or type(intent.max_age_ms) is not int
                or intent.created_at_ms<=0 or intent.max_age_ms<=0
                or now_ms-intent.created_at_ms<=intent.max_age_ms):
                return None
            stored=self.get_campaign(campaign.campaign_id)
            if (stored is None or stored["state_revision"]!=campaign.state_revision
                or receipt["campaign_revision"]!=campaign.state_revision
                or stored["symbol"]!=intent.symbol or stored["side"]!=intent.side
                or stored["state"]!=("ENTRY_PENDING" if intent.purpose=="CAMPAIGN_ENTRY" else "ADD_ON_PENDING")
                or (stored["position_qty"]!=0 if intent.purpose=="CAMPAIGN_ENTRY" else stored["position_qty"]<=0)
                or json.loads(stored["tags_json"] or "{}").get("pending_order_client_id")!=client_id
                or self.state_get("entry_client_order_id:"+campaign.symbol,"")!=client_id
                or not math.isfinite(float(intent.risk_quote)) or float(intent.risk_quote)<=0
                or stored["pending_risk_quote"]!=float(intent.risk_quote)
                or stored["capital_reserved_quote"]!=float(intent.capital_reserved_quote)):
                return None
        except (ValueError,TypeError,KeyError,OverflowError,AttributeError):
            return None
        if self.conn.execute("SELECT 1 FROM campaign_orders WHERE symbol=? AND client_order_id=?",
                             (campaign.symbol,client_id)).fetchone() is not None:
            return None
        if self.conn.execute("SELECT 1 FROM execution_events WHERE intent_id=? AND event='BINANCE_SUBMITTED'",
                             (intent.intent_id,)).fetchone() is not None:
            return None
        if self.conn.execute(
                "UPDATE execution_intents SET status='BLOCKED',reason='R54_RECOVERY_NOT_DISPATCHED' "
                "WHERE intent_id=? AND status=?",(intent.intent_id,row["status"])).rowcount!=1:
            return None
        self.save_execution_event(intent.intent_id,"OUTBOX_RECOVERED_NOT_DISPATCHED",
            {"previous_status":row["status"],"campaign_revision":campaign.state_revision,
             "client_order_id":client_id,"observed_at_ms":now_ms})
        return intent

    @_db_locked
    def save_execution_intent(self, intent, status, reason=''):
        # Exposure transport must never overwrite a previous accepted or
        # uncertain operation, even from a second process using the same ID.
        exposure = {"CAMPAIGN_ENTRY","CAMPAIGN_ADD_ON"}
        if intent.purpose in exposure:
            with self.transaction():
                row = self.conn.execute("SELECT * FROM execution_intents WHERE intent_id=?",
                                        (intent.intent_id,)).fetchone()
                if row is not None:
                    if (row["symbol"],row["side"],row["order_type"],row["purpose"],
                            row["required_context_versions_json"],row["hypothesis_id"],
                            row["invalidation_level"],row["client_order_id"]) != (
                            intent.symbol,intent.side,intent.order_type,intent.purpose,
                            json.dumps(dict(intent.required_context_versions),sort_keys=True),
                            intent.hypothesis_id,float(intent.invalidation_level or 0.0),
                            intent.client_order_id):
                        return False
                    allowed = {"PREPARED": {"PENDING"}, "PENDING": {"DISPATCHING","BLOCKED"},
                               "DISPATCHING": {"SUBMITTED","AMBIGUOUS","BLOCKED"}}
                    if status not in allowed.get(row["status"],set()):
                        return False
                    if row["status"] == "PREPARED" or status == "DISPATCHING":
                        from dataclasses import asdict
                        import hashlib
                        prepared = self.conn.execute(
                            "SELECT payload_json FROM execution_events WHERE intent_id=? AND event='OUTBOX_PREPARED'",
                            (intent.intent_id,)).fetchall()
                        # Recheck the whole immutable plan at dispatch claim, not
                        # only when changing PREPARED to PENDING. The anonymous
                        # legacy barrier (no campaign/client ID) has no outbox;
                        # it is not a valid managed campaign submission.
                        managed = bool(prepared or intent.campaign_id or row["client_order_id"] or row["status"]=="PREPARED")
                        if managed:
                            if len(prepared) != 1:
                                return False
                            try:
                                saved = json.loads(prepared[0]["payload_json"])
                                raw = saved["payload"]
                                if hashlib.sha256(raw.encode("utf-8")).hexdigest()!=saved["sha256"]:
                                    return False
                                envelope=json.loads(raw)
                                expected = envelope["intent"]
                                actual = json.loads(json.dumps(asdict(intent),allow_nan=False))
                                if envelope.get("schema")!="CAMPAIGN_INTENT_V1" or expected != actual:
                                    return False
                            except (TypeError,ValueError,KeyError,AttributeError):
                                return False
                        if status=="DISPATCHING" and managed:
                            try:
                                self._require_resolved_risk_ledger()
                                if any(str(self.state_get(flag,"false")).strip().lower() not in {"false","0",""} for flag in ("kill_switch_latched","entry_admission_paused")):
                                    return False
                            except RuntimeError:
                                return False
                    return self.conn.execute(
                        "UPDATE execution_intents SET status=?,reason=? WHERE intent_id=? AND status=?",
                        (status,reason,intent.intent_id,row["status"])).rowcount==1
                if status not in {"PREPARED","PENDING"}:
                    return False
                if intent.client_order_id and self.conn.execute(
                        "SELECT 1 FROM execution_intents WHERE client_order_id=? AND purpose IN ('CAMPAIGN_ENTRY','CAMPAIGN_ADD_ON')",
                        (intent.client_order_id,)).fetchone() is not None:
                    return False
                self.conn.execute(
                    "INSERT INTO execution_intents(intent_id,symbol,side,order_type,purpose,"
                    "required_context_versions_json,hypothesis_id,invalidation_level,status,reason,client_order_id)"
                    " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    (intent.intent_id,intent.symbol,intent.side,intent.order_type,intent.purpose,
                     json.dumps(dict(intent.required_context_versions),sort_keys=True),intent.hypothesis_id,
                     float(intent.invalidation_level or 0.0),status,reason,intent.client_order_id))
                return True
        self.conn.execute(
            '''INSERT OR REPLACE INTO execution_intents(
                intent_id,symbol,side,order_type,purpose,
                required_context_versions_json,hypothesis_id,invalidation_level,status,reason,client_order_id
            ) VALUES(?,?,?,?,?,?,?,?,?,?,?)''',
            (
                intent.intent_id,
                intent.symbol,
                intent.side,
                intent.order_type,
                intent.purpose,
                json.dumps(dict(intent.required_context_versions), sort_keys=True),
                intent.hypothesis_id,
                float(intent.invalidation_level or 0.0),
                status,
                reason,
                getattr(intent, 'client_order_id', ''),
            ),
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def save_execution_event(self, intent_id, event, payload=None):
        self.conn.execute(
            'INSERT INTO execution_events(intent_id,event,payload_json) VALUES(?,?,?)',
            (intent_id, event, json.dumps(payload, default=str) if payload is not None else None),
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def log_event(self, level, event, message, raw=None):
        self.conn.execute(
            'INSERT INTO events(level,event,message,raw_json) VALUES(?,?,?,?)',
            (
                level,
                event,
                message,
                json.dumps(raw, default=str) if raw is not None else None
            )
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def save_market_context(self, context):
        """Persist the latest immutable MTF context for restart/audit recovery."""
        payload = context.to_dict() if hasattr(context, "to_dict") else context
        self.conn.execute(
            """INSERT INTO market_context(symbol,interval,version,candle_close_time_ms,context_json,updated_at)
               VALUES(?,?,?,?,?,?)
               ON CONFLICT(symbol,interval) DO UPDATE SET
                 version=excluded.version,
                 candle_close_time_ms=excluded.candle_close_time_ms,
                 context_json=excluded.context_json,
                 updated_at=excluded.updated_at""",
            (str(context.symbol).upper(), str(context.interval).lower(), int(context.version),
             int(context.candle_close_time_ms), json.dumps(payload, default=str, sort_keys=True),
             datetime.now(timezone.utc).isoformat()),
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def save_wave_state(self, symbol, side, payload):
        """Persist the selected wave hypothesis/state independently of trade rows."""
        self.conn.execute(
            """INSERT INTO wave_state(symbol,side,phase,state_json,updated_at)
               VALUES(?,?,?,?,?)
               ON CONFLICT(symbol,side) DO UPDATE SET
                 phase=excluded.phase,
                 state_json=excluded.state_json,
                 updated_at=excluded.updated_at""",
            (str(symbol).upper(), str(side).upper(), str(payload.get("phase", "UNKNOWN")),
             json.dumps(payload, default=str, sort_keys=True), datetime.now(timezone.utc).isoformat()),
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def load_wave_state(self, symbol, side):
        row = self.conn.execute(
            "SELECT state_json FROM wave_state WHERE symbol=? AND side=?",
            (str(symbol).upper(), str(side).upper()),
        ).fetchone()
        if not row:
            return None
        try:
            return json.loads(row["state_json"])
        except Exception:
            return None

    @_db_locked
    def save_order(self, data):
        oid = (
            str(data.get('orderId'))
            if data.get('orderId') is not None
            else None
        )
        vals = (
            data.get('side'),
            data.get('type'),
            str(data.get('orderListId'))
            if data.get('orderListId') is not None
            else None,
            data.get('clientOrderId'),
            data.get('status'),
            self._num(data.get('price')),
            self._num(data.get('stopPrice')),
            self._num(data.get('origQty')),
            json.dumps(data, default=str)
        )
        if oid:
            r = self.conn.execute(
                'SELECT id FROM orders WHERE symbol=? AND order_id=?',
                (data.get('symbol'), oid)
            ).fetchone()
            if r:
                self.conn.execute(
                    'UPDATE orders SET side=?,type=?,order_list_id=?,'
                    'client_order_id=?,status=?,price=?,stop_price=?,'
                    'quantity=?,raw_json=? WHERE id=?',
                    vals + (r['id'],)
                )
                if not self._transaction_active:
                    self.conn.commit()
                return

        self.conn.execute(
            'INSERT INTO orders('
            'symbol,side,type,order_id,order_list_id,client_order_id,'
            'status,price,stop_price,quantity,raw_json'
            ') VALUES(?,?,?,?,?,?,?,?,?,?,?)',
            (
                data.get('symbol'),
                data.get('side'),
                data.get('type'),
                oid,
                str(data.get('orderListId'))
                if data.get('orderListId') is not None
                else None,
                data.get('clientOrderId'),
                data.get('status'),
                self._num(data.get('price')),
                self._num(data.get('stopPrice')),
                self._num(data.get('origQty')),
                json.dumps(data, default=str)
            )
        )
        if not self._transaction_active:
            self.conn.commit()

    @staticmethod
    def _num(v):
        if v in (None, ''):
            return None
        try:
            return float(v)
        except (TypeError, ValueError):
            return None

    @_db_locked
    def open_trade(self, symbol=None):
        if symbol:
            r = self.conn.execute(
                'SELECT * FROM trades '
                'WHERE symbol=? AND exit_time IS NULL '
                'ORDER BY id DESC LIMIT 1',
                (str(symbol).upper(),)
            ).fetchone()
        else:
            r = self.conn.execute(
                'SELECT * FROM trades '
                'WHERE exit_time IS NULL '
                'ORDER BY id DESC LIMIT 1'
            ).fetchone()
        return dict(r) if r else None

    @_db_locked
    def open_trades(self):
        rows = self.conn.execute(
            'SELECT * FROM trades '
            'WHERE exit_time IS NULL '
            'ORDER BY id ASC'
        ).fetchall()
        return [dict(r) for r in rows]

    @_db_locked
    def trade_by_entry_client_order_id(self, client_order_id):
        r = self.conn.execute(
            'SELECT * FROM trades '
            'WHERE entry_client_order_id=? '
            'ORDER BY id DESC LIMIT 1',
            (str(client_order_id),)
        ).fetchone()
        return dict(r) if r else None

    @_db_locked
    def save_trade(self, **kwargs):
        now = datetime.now(timezone.utc).isoformat()
        kwargs.setdefault('updated_at', now)
        cols = ','.join(kwargs)
        cur = self.conn.execute(
            f'INSERT INTO trades({cols}) VALUES({",".join("?" for _ in kwargs)})',
            tuple(kwargs.values())
        )
        if not self._transaction_active:
            self.conn.commit()
        return cur.lastrowid

    @_db_locked
    def update_trade_oco(
        self,
        trade_id,
        order_list_id,
        list_client_order_id=None,
        stop_price=None,
        take_profit_price=None,
        risk_pct=None,
    ):
        self.conn.execute(
            'UPDATE trades SET '
            'exit_order_list_id=?, '
            'exit_order_list_client_id=COALESCE(?,exit_order_list_client_id), '
            'stop_price=COALESCE(?,stop_price), '
            'take_profit_price=COALESCE(?,take_profit_price), '
            'risk_pct=COALESCE(?,risk_pct), '
            'updated_at=? '
            'WHERE id=? AND exit_time IS NULL',
            (
                str(order_list_id),
                list_client_order_id,
                self._num(stop_price),
                self._num(take_profit_price),
                self._num(risk_pct),
                datetime.now(timezone.utc).isoformat(),
                int(trade_id),
            )
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def update_trade_quantity(self, trade_id, quantity):
        self.conn.execute(
            'UPDATE trades SET quantity=?,updated_at=? '
            'WHERE id=? AND exit_time IS NULL',
            (
                self._num(quantity),
                datetime.now(timezone.utc).isoformat(),
                int(trade_id),
            )
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def update_trade_position(self, trade_id, quantity, entry_price=None):
        """Synchronize the journaled position after a Futures campaign add-on."""
        assignments = ['quantity=?', 'updated_at=?']
        params = [
            self._num(quantity),
            datetime.now(timezone.utc).isoformat(),
        ]
        if entry_price is not None:
            assignments.insert(1, 'entry_price=?')
            params.insert(1, self._num(entry_price))
        params.append(int(trade_id))
        self.conn.execute(
            'UPDATE trades SET ' + ','.join(assignments) +
            ' WHERE id=? AND exit_time IS NULL',
            tuple(params),
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def close_trade(
        self,
        trade_id,
        exit_time,
        exit_price,
        pnl,
        pnl_pct,
        reason,
        exit_order_list_id=None,
        fees=0,
    ):
        self.conn.execute(
            'UPDATE trades SET '
            'exit_time=?,exit_price=?,pnl=?,pnl_pct=?,reason=?,'
            'exit_order_list_id=COALESCE(?,exit_order_list_id),'
            'fees=?,updated_at=? '
            'WHERE id=? AND exit_time IS NULL',
            (
                exit_time,
                exit_price,
                pnl,
                pnl_pct,
                reason,
                exit_order_list_id,
                fees,
                datetime.now(timezone.utc).isoformat(),
                int(trade_id),
            )
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def save_trade_journal(
        self,
        trade_id,
        entry_context=None,
        exit_context=None,
        mfe_pct=None,
        mae_pct=None,
        duration_seconds=None,
        diagnosis=None,
        diagnosis_detail=None,
    ):
        self.conn.execute(
            """
            INSERT INTO trade_journal(
                trade_id, entry_context_json, exit_context_json,
                mfe_pct, mae_pct, duration_seconds, diagnosis,
                diagnosis_detail_json
            ) VALUES(?,?,?,?,?,?,?,?)
            ON CONFLICT(trade_id) DO UPDATE SET
                entry_context_json=COALESCE(
                    excluded.entry_context_json,
                    trade_journal.entry_context_json
                ),
                exit_context_json=COALESCE(
                    excluded.exit_context_json,
                    trade_journal.exit_context_json
                ),
                mfe_pct=COALESCE(
                    excluded.mfe_pct,
                    trade_journal.mfe_pct
                ),
                mae_pct=COALESCE(
                    excluded.mae_pct,
                    trade_journal.mae_pct
                ),
                duration_seconds=COALESCE(
                    excluded.duration_seconds,
                    trade_journal.duration_seconds
                ),
                diagnosis=COALESCE(
                    excluded.diagnosis,
                    trade_journal.diagnosis
                ),
                diagnosis_detail_json=COALESCE(
                    excluded.diagnosis_detail_json,
                    trade_journal.diagnosis_detail_json
                )
            """,
            (
                int(trade_id),
                json.dumps(entry_context, default=str)
                if entry_context is not None else None,
                json.dumps(exit_context, default=str)
                if exit_context is not None else None,
                self._num(mfe_pct),
                self._num(mae_pct),
                self._num(duration_seconds),
                diagnosis,
                json.dumps(diagnosis_detail, default=str)
                if diagnosis_detail is not None else None,
            ),
        )
        if not self._transaction_active:
            self.conn.commit()

    @staticmethod
    def _decode_json(value, default=None):
        if not value:
            return default
        try:
            return json.loads(value)
        except (TypeError, ValueError, json.JSONDecodeError):
            return default

    @_db_locked
    def get_trade_journal(self, trade_id):
        r = self.conn.execute(
            'SELECT * FROM trade_journal WHERE trade_id=?',
            (int(trade_id),)
        ).fetchone()
        if not r:
            return None
        item = dict(r)
        item['entry_context'] = self._decode_json(
            item.pop('entry_context_json'),
            {}
        )
        item['exit_context'] = self._decode_json(
            item.pop('exit_context_json'),
            {}
        )
        item['diagnosis_detail'] = self._decode_json(
            item.pop('diagnosis_detail_json'),
            {}
        )
        return item

    @_db_locked
    def recent_trade_journal(self, limit=100):
        rows = self.conn.execute(
            'SELECT t.*, j.diagnosis, j.mfe_pct, j.mae_pct, '
            'j.duration_seconds, j.entry_context_json, '
            'j.exit_context_json, j.diagnosis_detail_json '
            'FROM trades t LEFT JOIN trade_journal j '
            'ON j.trade_id=t.id '
            'ORDER BY t.id DESC LIMIT ?',
            (max(1, min(int(limit), 500)),)
        ).fetchall()
        result = []
        for r in rows:
            item = dict(r)
            item['entry_context'] = self._decode_json(
                item.pop('entry_context_json'), {}
            )
            item['exit_context'] = self._decode_json(
                item.pop('exit_context_json'), {}
            )
            item['diagnosis_detail'] = self._decode_json(
                item.pop('diagnosis_detail_json'), {}
            )
            result.append(item)
        return result

    @_db_locked
    def learning_summary(self):
        totals = self.conn.execute(
            "SELECT COUNT(*) total, "
            "SUM(CASE WHEN pnl>0 THEN 1 ELSE 0 END) wins, "
            "SUM(CASE WHEN pnl<0 THEN 1 ELSE 0 END) losses, "
            "COALESCE(SUM(pnl),0) pnl, "
            "COALESCE(AVG(CASE WHEN pnl>0 THEN pnl END),0) avg_win, "
            "COALESCE(AVG(CASE WHEN pnl<0 THEN pnl END),0) avg_loss "
            "FROM trades WHERE exit_time IS NOT NULL"
        ).fetchone()

        diagnoses = self.conn.execute(
            "SELECT COALESCE(diagnosis,'UNCLASSIFIED') diagnosis, "
            "COUNT(*) count, COALESCE(SUM(t.pnl),0) pnl, "
            "COALESCE(AVG(t.pnl),0) avg_pnl "
            "FROM trades t LEFT JOIN trade_journal j "
            "ON j.trade_id=t.id "
            "WHERE t.exit_time IS NOT NULL "
            "GROUP BY COALESCE(diagnosis,'UNCLASSIFIED') "
            "ORDER BY count DESC"
        ).fetchall()

        rows = self.recent_trade_journal(500)
        closed = [x for x in rows if x.get('exit_time')]

        def group(field):
            buckets = {}
            for item in closed:
                ctx = item.get('entry_context') or {}
                raw = (
                    ctx.get(field)
                    if ctx.get(field) is not None
                    else item.get(field)
                )
                if field == 'score_bucket':
                    score = float(ctx.get('score') or 0.0)
                    raw = (
                        f"{int(score // 10) * 10}-"
                        f"{int(score // 10) * 10 + 9}"
                    )
                key = str(raw if raw is not None else 'UNKNOWN')
                b = buckets.setdefault(
                    key,
                    {'count': 0, 'wins': 0, 'losses': 0, 'pnl': 0.0}
                )
                pnl = float(item.get('pnl') or 0.0)
                b['count'] += 1
                b['pnl'] += pnl
                if pnl > 0:
                    b['wins'] += 1
                elif pnl < 0:
                    b['losses'] += 1
            for b in buckets.values():
                b['win_rate'] = b['wins'] / max(1, b['count'])
            return sorted(
                buckets.items(),
                key=lambda kv: (kv[1]['pnl'], kv[1]['count']),
                reverse=True,
            )

        gross_profit = sum(
            max(0.0, float(x.get('pnl') or 0.0))
            for x in closed
        )
        gross_loss = sum(
            min(0.0, float(x.get('pnl') or 0.0))
            for x in closed
        )
        running = peak = max_dd = 0.0
        best_trade = worst_trade = None
        durations = []
        mfes = []
        maes = []

        for item in reversed(closed):
            pnl = float(item.get('pnl') or 0.0)
            running += pnl
            peak = max(peak, running)
            max_dd = max(max_dd, peak - running)
            best_trade = (
                pnl if best_trade is None else max(best_trade, pnl)
            )
            worst_trade = (
                pnl if worst_trade is None else min(worst_trade, pnl)
            )
            if item.get('duration_seconds') is not None:
                durations.append(float(item['duration_seconds']))
            if item.get('mfe_pct') is not None:
                mfes.append(float(item['mfe_pct']))
            if item.get('mae_pct') is not None:
                maes.append(float(item['mae_pct']))

        return {
            'total': int(totals['total'] or 0),
            'wins': int(totals['wins'] or 0),
            'losses': int(totals['losses'] or 0),
            'win_rate': (
                float(totals['wins'] or 0)
                / float(totals['total'] or 1)
            ),
            'pnl': float(totals['pnl'] or 0),
            'avg_win': float(totals['avg_win'] or 0),
            'avg_loss': float(totals['avg_loss'] or 0),
            'expectancy': (
                float(totals['pnl'] or 0)
                / max(1, int(totals['total'] or 0))
            ),
            'profit_factor': (
                gross_profit / abs(gross_loss)
                if gross_loss < 0 else None
            ),
            'max_drawdown_quote': round(max_dd, 8),
            'best_trade_quote': best_trade,
            'worst_trade_quote': worst_trade,
            'avg_duration_seconds': (
                sum(durations) / len(durations)
                if durations else None
            ),
            'avg_mfe_pct': (
                sum(mfes) / len(mfes)
                if mfes else None
            ),
            'avg_mae_pct': (
                sum(maes) / len(maes)
                if maes else None
            ),
            'diagnoses': [dict(x) for x in diagnoses],
            'by_wave': group('wave_position'),
            'by_symbol': group('symbol'),
            'by_signal_family': group('signal_family'),
            'by_score_bucket': group('score_bucket'),
        }

    # ------------------------------------------------------------------
    # Trading campaign persistence
    # ------------------------------------------------------------------

    @_db_locked
    def save_campaign(self, campaign):
        data = campaign.to_dict() if hasattr(campaign, "to_dict") else dict(campaign)
        expected = data.get("state_revision", 0)
        if type(expected) is not int or expected < 0:
            raise RuntimeError("CAMPAIGN_REVISION_INVALID")
        with self.transaction():
            row = self.conn.execute(
                "SELECT state_revision FROM campaigns WHERE campaign_id=?",
                (str(data["campaign_id"]),),
            ).fetchone()
            actual = int(row["state_revision"]) if row is not None else 0
            if actual != expected:
                raise RuntimeError(
                    f"CAMPAIGN_STATE_REVISION_CONFLICT:{data['campaign_id']}:expected={expected}:actual={actual}"
                )
            next_revision = actual + 1
            cursor = self.conn.execute(
            """INSERT INTO campaigns(
                campaign_id,updated_at,symbol,side,execution_timeframe,state,
                origin_signal_id,current_signal_id,current_signal_type,
                position_qty,average_entry_price,initial_stop_price,current_stop_price,
                structural_stop_source,additions,tranche_index,realized_pnl_quote,
                unrealized_pnl_quote,open_risk_quote,pending_risk_quote,
                capital_reserved_quote,wave_context_json,health,next_action,
                reconciliation_state,exit_reason,tags_json,state_revision
            ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(campaign_id) DO UPDATE SET
                updated_at=excluded.updated_at,symbol=excluded.symbol,side=excluded.side,
                execution_timeframe=excluded.execution_timeframe,state=excluded.state,
                origin_signal_id=excluded.origin_signal_id,current_signal_id=excluded.current_signal_id,
                current_signal_type=excluded.current_signal_type,position_qty=excluded.position_qty,
                average_entry_price=excluded.average_entry_price,initial_stop_price=excluded.initial_stop_price,
                current_stop_price=excluded.current_stop_price,structural_stop_source=excluded.structural_stop_source,
                additions=excluded.additions,tranche_index=excluded.tranche_index,
                realized_pnl_quote=excluded.realized_pnl_quote,unrealized_pnl_quote=excluded.unrealized_pnl_quote,
                open_risk_quote=excluded.open_risk_quote,pending_risk_quote=excluded.pending_risk_quote,
                capital_reserved_quote=excluded.capital_reserved_quote,wave_context_json=excluded.wave_context_json,
                health=excluded.health,next_action=excluded.next_action,
                reconciliation_state=excluded.reconciliation_state,exit_reason=excluded.exit_reason,
                tags_json=excluded.tags_json,state_revision=excluded.state_revision
                WHERE campaigns.state_revision=?""",
            (
                data["campaign_id"], datetime.now(timezone.utc).isoformat(), data["symbol"], data["side"],
                data["execution_timeframe"], data["state"], data.get("origin_signal_id",""),
                data.get("current_signal_id",""), data.get("current_signal_type",""),
                float(data.get("position_qty",0) or 0), float(data.get("average_entry_price",0) or 0),
                float(data.get("initial_stop_price",0) or 0), float(data.get("current_stop_price",0) or 0),
                data.get("structural_stop_source",""), int(data.get("additions",0) or 0),
                int(data.get("tranche_index",0) or 0), float(data.get("realized_pnl_quote",0) or 0),
                float(data.get("unrealized_pnl_quote",0) or 0), float(data.get("open_risk_quote",0) or 0),
                float(data.get("pending_risk_quote",0) or 0), float(data.get("capital_reserved_quote",0) or 0),
                json.dumps(data.get("wave_context",{}),default=str,sort_keys=True),
                data.get("health","GREEN"),data.get("next_action","WAIT"),data.get("reconciliation_state","CLEAN"),
                data.get("exit_reason",""),json.dumps(data.get("tags",{}),default=str,sort_keys=True),
                next_revision, expected,
            ),
            )
            if cursor.rowcount != 1:
                raise RuntimeError("CAMPAIGN_STATE_REVISION_CONFLICT")
            if isinstance(campaign, dict):
                self._campaign_revision_undo.append((campaign, campaign.get("state_revision")))
                campaign["state_revision"] = next_revision
            else:
                self._campaign_revision_undo.append((campaign, campaign.state_revision))
                campaign.state_revision = next_revision

    @_db_locked
    def get_campaign(self, campaign_id):
        row=self.conn.execute("SELECT * FROM campaigns WHERE campaign_id=?",(str(campaign_id),)).fetchone()
        return dict(row) if row else None

    @_db_locked
    def open_campaigns(self):
        rows=self.conn.execute(
            "SELECT * FROM campaigns WHERE state NOT IN ('CLOSED','FLAT') ORDER BY updated_at DESC"
        ).fetchall()
        return [dict(r) for r in rows]

    @_db_locked
    def terminal_campaign_signal_state(self, signal_id):
        """Irreversible formation facts, independent of bounded UI history.

        CANCELLED and EXPIRED alone are not proof that a formation is
        consumed or structurally invalidated.
        """
        row = self.conn.execute(
            "SELECT state FROM campaign_signals WHERE signal_id=? "
            "AND state IN ('FILLED','INVALIDATED','SUPERSEDED','REPLACED')",
            (str(signal_id),),
        ).fetchone()
        return row["state"] if row is not None else None

    @_db_locked
    def require_unconsumed_campaign_signal(self, signal_id):
        state = self.terminal_campaign_signal_state(signal_id)
        if state is not None:
            raise RuntimeError("CAMPAIGN_SIGNAL_TERMINAL:" + state)

    @_db_locked
    def save_campaign_signal(self, signal, campaign_id, state="DETECTED", supersedes_signal_id=""):
        data = signal.to_dict() if hasattr(signal, "to_dict") else dict(signal)
        st = data.get("signal_type")
        role = data.get("role")
        # A conditional INSERT protects consumed identities even if
        # another SQLite connection changes the state before this write.
        cur = self.conn.execute(
            """INSERT OR REPLACE INTO campaign_signals(
                signal_id,campaign_id,symbol,side,signal_type,role,timeframe,
                signal_bar_time_ms,trigger_price,protective_reference,invalidation_price,
                teeth_at_detection,angulation_score,wave_confidence,wave_exhaustion_risk,
                htf_confirmed,state,source_candle_index,expires_at_ms,context_versions_json,reason,supersedes_signal_id
            ) SELECT ?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?
              WHERE NOT EXISTS (
                SELECT 1 FROM campaign_signals WHERE signal_id=?
                AND state IN ('FILLED','INVALIDATED','SUPERSEDED','REPLACED')
              )""",
            (
                data["signal_id"], str(campaign_id), data["symbol"], data["side"],
                st.value if hasattr(st,"value") else st, role.value if hasattr(role,"value") else role,
                data["timeframe"], int(data["signal_bar_time_ms"]), float(data["trigger_price"]),
                float(data["protective_reference"]), float(data.get("invalidation_price",0) or 0),
                float(data.get("teeth_at_detection",0) or 0), float(data.get("angulation_score",0) or 0),
                float(data.get("wave_confidence",0) or 0), float(data.get("wave_exhaustion_risk",0) or 0),
                1 if data.get("htf_confirmed") else 0, state, int(data.get("source_candle_index",-1) or -1),
                int(data.get("expires_at_ms",0) or 0), json.dumps(data.get("context_versions",{}),sort_keys=True),
                data.get("reason",""), supersedes_signal_id or None, data["signal_id"],
            ),
        )
        if cur.rowcount != 1:
            if not self._transaction_active:
                self.conn.rollback()
            self.require_unconsumed_campaign_signal(data["signal_id"])
            raise RuntimeError("CAMPAIGN_SIGNAL_WRITE_NOT_APPLIED")
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def set_campaign_signal_state(self, signal_id, state):
        # A confirmed racing fill takes precedence over structural
        # invalidation. Rescans and cancellations cannot undo terminal facts.
        self.conn.execute(
            """UPDATE campaign_signals SET state=? WHERE signal_id=?
               AND (state NOT IN ('FILLED','INVALIDATED','SUPERSEDED','REPLACED')
                    OR state=? OR ?='FILLED')""",
            (str(state),str(signal_id),str(state),str(state)),
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def active_campaign_signals(self, campaign_id):
        rows=self.conn.execute(
            "SELECT * FROM campaign_signals WHERE campaign_id=? AND state IN ('DETECTED','ARMED') ORDER BY signal_bar_time_ms",
            (str(campaign_id),),
        ).fetchall()
        return [dict(r) for r in rows]

    @_db_locked
    def save_campaign_order(self, record):
        data=record.to_dict() if hasattr(record,"to_dict") else dict(record)
        self.conn.execute(
            """INSERT INTO campaign_orders(
                campaign_id,signal_id,symbol,side,purpose,order_type,order_id,order_list_id,
                client_order_id,status,price,stop_price,quantity,risk_quote,capital_reserved_quote,raw_json
            ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            (
                data.get("campaign_id",""),data.get("signal_id",""),data.get("symbol",""),data.get("side",""),
                data.get("purpose",""),data.get("order_type",""),data.get("order_id"),data.get("order_list_id"),
                data.get("client_order_id"),data.get("status",""),float(data.get("price",0) or 0),
                float(data.get("stop_price",0) or 0),float(data.get("quantity",0) or 0),
                float(data.get("risk_quote",0) or 0),float(data.get("capital_reserved_quote",0) or 0),
                json.dumps(data.get("raw_json",data),default=str),
            ),
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def save_campaign_fill(self, fill):
        data=fill if isinstance(fill,dict) else dict(fill)
        self.conn.execute(
            """INSERT INTO campaign_fills(
                campaign_id,order_id,symbol,side,quantity,price,quote_quantity,
                fee_quote,commission_base,commission_asset,raw_json
            ) VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
            (
                data.get("campaign_id",""),data.get("order_id"),data.get("symbol",""),
                data.get("side",""),float(data.get("quantity",0) or 0),float(data.get("price",0) or 0),
                float(data.get("quote_quantity",0) or 0),float(data.get("fee_quote",0) or 0),
                float(data.get("commission_base",0) or 0),data.get("commission_asset",""),
                json.dumps(data,default=str),
            ),
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def log_campaign_event(self, campaign_id, event, *, level="INFO", signal_id=None, order_id=None, reason="", payload=None):
        self.conn.execute(
            """INSERT INTO campaign_events(campaign_id,event,level,signal_id,order_id,reason,payload_json)
               VALUES(?,?,?,?,?,?,?)""",
            (str(campaign_id),str(event),str(level),signal_id,order_id,str(reason),
             json.dumps(payload,default=str,sort_keys=True) if payload is not None else None),
        )
        if not self._transaction_active:
            self.conn.commit()

    @_db_locked
    def campaign_risk_reserved_quote(self):
        row=self.conn.execute(
            "SELECT COALESCE(SUM(open_risk_quote),0)+COALESCE(SUM(pending_risk_quote),0) AS risk "
            "FROM campaigns WHERE state NOT IN ('CLOSED','FLAT')"
        ).fetchone()
        return float(row["risk"] or 0.0)

    @staticmethod
    def _bounded_quote_decimal(value, *, positive=False):
        """Finite decimal domain shared with the Android equity boundary.

        Reject out-of-domain values before arithmetic. In particular a finite
        context must never round an arbitrarily precise signed equity UP into
        authorization. SQLite REAL amounts are evaluated as represented.
        """
        v = Decimal(str(value))
        if not v.is_finite() or v < 0 or (positive and v == 0):
            raise ValueError("unverified quote amount")
        t = v.as_tuple()
        if len(t.digits) > 128 or not -128 <= t.exponent <= 128:
            raise ValueError("quote precision outside bounded domain")
        return v

    def record_entry_fill_observation(self, campaign, client_id, order, *, account_id=None):
        """Durable cumulative observation, not an individual trade/financial receipt.

        Preserve contradictory responses before raising. A seen positive fill
        fences new commitments until its owned position and risk are finalized.
        No exchange I/O, no release, no inferred fee or execution identity.
        """
        terminal = {"FILLED", "CANCELED", "CANCELLED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED"}
        key = "entry_fill_audit:" + campaign.symbol
        fields = {k: str(order.get(k, "")) for k in
                  ("symbol", "side", "clientOrderId", "orderId", "actualOrderId", "status")}
        fields["status"] = fields["status"].upper()
        if fields["status"] == "CANCELLED":
            fields["status"] = "CANCELED"
        fields["executedQty"] = str(order.get("executedQty", order.get("cumQty", "")))
        fields["avgPrice"] = str(order.get("avgPrice", "0"))
        reason = ""
        qty = avg = None
        def spelling(value):
            if value == 0:
                return "0"
            raw = format(value, 'f')
            return raw.rstrip('0').rstrip('.') if '.' in raw else raw
        try:
            qty = self._bounded_quote_decimal(fields["executedQty"])
            avg = self._bounded_quote_decimal(fields["avgPrice"])
            fields["executedQty"] = spelling(qty)
            fields["avgPrice"] = spelling(avg)
            if (fields["status"] in {"FILLED", "PARTIALLY_FILLED"} and qty == 0
                    or qty > 0 and fields["status"] not in (terminal - {"REJECTED"}) | {"PARTIALLY_FILLED"}):
                raise ValueError("inconsistent cumulative execution status")
        except (ValueError, ArithmeticError, TypeError):
            reason = "ENTRY_FILL_QUANTITY_OR_PRICE_UNPROVEN"
        if (fields["symbol"] != campaign.symbol or fields["side"] != campaign.side
                or fields["clientOrderId"] != client_id or not fields["orderId"]):
            reason = "ENTRY_FILL_IDENTITY_UNPROVEN"
        with self.transaction():
            retired = self.conn.execute("SELECT * FROM retired_entry_orders WHERE campaign_id=? AND client_id=?",
                (campaign.campaign_id,client_id)).fetchone()
            if (not reason and retired is not None and account_id is not None
                    and retired["account_id"]==account_id and retired["symbol"]==campaign.symbol
                    and retired["side"]==campaign.side and retired["receipt_json"]==json.dumps(fields,sort_keys=True)
                    and self.state_get("entry_client_order_id:"+campaign.symbol)!=client_id):
                # An exact authenticated replay is not a new obligation and
                # must neither re-open the old owner nor clear any live fence.
                return fields
            owner = self.get_campaign(campaign.campaign_id)
            if (owner is None or owner["symbol"] != campaign.symbol or owner["side"] != campaign.side
                    or owner["state"] in {"CLOSED","FLAT"}
                    or self.state_get("entry_client_order_id:" + campaign.symbol) != client_id):
                reason = "ENTRY_FILL_OWNER_CHANGED"
            latch = self.state_get(key)
            if latch is not None and latch != client_id:
                reason = "ENTRY_FILL_OTHER_OBLIGATION_UNRESOLVED"
            previous = self.conn.execute(
                "SELECT reason,payload_json FROM campaign_events WHERE campaign_id=? "
                "AND event='ENTRY_FILL_OBSERVATION' AND order_id=? ORDER BY id",
                (campaign.campaign_id, client_id)).fetchall()
            known_positive=False
            for row in previous:
                # Preserve the primary malformed-receipt or identity diagnosis.
                if reason:
                    break
                if row["reason"]:
                    reason = "ENTRY_FILL_PRIOR_CONFLICT_UNRESOLVED"
                    break
                try:
                    old = json.loads(row["payload_json"])
                    old_qty = self._bounded_quote_decimal(old["executedQty"])
                    old_avg = self._bounded_quote_decimal(old["avgPrice"])
                    known_positive = known_positive or old_qty > 0
                    if (qty is None or avg is None or qty < old_qty or fields["orderId"] != old["orderId"]
                            or fields["actualOrderId"] != old["actualOrderId"]
                            or (old["status"] in terminal and (qty != old_qty or fields["status"] != old["status"]))
                            or (qty == old_qty and old_avg > 0 and avg != old_avg)):
                        reason = "ENTRY_FILL_CUMULATIVE_CONFLICT"
                        break
                except (ValueError, KeyError, TypeError, ArithmeticError):
                    reason = "ENTRY_FILL_HISTORY_UNPROVEN"
                    break
            unresolved=bool(reason or (qty is not None and qty > 0) or known_positive)
            if unresolved or fields["status"] in terminal:
                payload = json.dumps(fields, sort_keys=True)
                if not any(r["reason"] == reason and r["payload_json"] == payload for r in previous):
                    self.log_campaign_event(campaign.campaign_id, "ENTRY_FILL_OBSERVATION",
                                            order_id=client_id, reason=reason, payload=fields)
                if unresolved and latch is None:
                    self.state_set(key, client_id)
                if reason:
                    # A second conflicting obligation cannot be erased when
                    # the first owner's valid finalization consumes its latch.
                    self.state_set("entry_fill_conflict:"+campaign.symbol,"RECONCILIATION_REQUIRED")
        if reason:
            raise RuntimeError(reason)
        return fields

    def archive_retired_entry(self,campaign,client_id,receipt,account_id):
        """Only called in the same writer transaction as the pointer release."""
        if not self._transaction_active or not account_id:
            raise RuntimeError("ENTRY_RETIREMENT_TRANSACTION_OR_ACCOUNT_UNPROVEN")
        if (receipt.get("symbol")!=campaign.symbol or receipt.get("side")!=campaign.side or
                receipt.get("clientOrderId")!=client_id or
                receipt.get("status") not in {"FILLED","CANCELED","EXPIRED","EXPIRED_IN_MATCH","REJECTED"}):
            raise RuntimeError("ENTRY_RETIREMENT_RECEIPT_UNPROVEN")
        self.conn.execute("INSERT INTO retired_entry_orders VALUES(?,?,?,?,?,?)",
            (campaign.campaign_id,client_id,account_id,campaign.symbol,campaign.side,json.dumps(receipt,sort_keys=True)))
        self._schedule_retired_financial_recheck("ENTRY",campaign.campaign_id,client_id,account_id,campaign.symbol)

    def record_r96_incremental_entry_page(self,campaign,client_id,receipt,account_id,rows,*,transport_unavailable=False):
        """Research-only durable projection before terminal/protection certification.

        Use the existing immutable trade table and campaign event transaction.
        Do not retire a pointer, release legacy reserve or authorize new exposure.
        A terminal R95 certificate later consumes the SAME individual trade IDs.
        """
        import hashlib
        from futures_entry_financial import entry_commitment, evaluate_trade_page, canonical_trade, canonical_id, PERMANENT_CONFLICTS
        dump=lambda x:json.dumps(x,sort_keys=True,separators=(",",":"),default=str)
        with self.transaction():
            self.state_set('r96_incremental_research','BLOCK_NEW_RISK')
            owner=self.get_campaign(campaign.campaign_id)
            observed=self.conn.execute("SELECT reason,payload_json FROM campaign_events WHERE campaign_id=? AND event='ENTRY_FILL_OBSERVATION' AND order_id=? ORDER BY id DESC LIMIT 1",(campaign.campaign_id,client_id)).fetchone()
            reason=None;plan=None;projection=None
            try:
                if (not account_id or not owner or owner['symbol']!=campaign.symbol or owner['side']!=campaign.side or
                        self.state_get('entry_client_order_id:'+campaign.symbol)!=client_id or
                        self.state_get('entry_fill_audit:'+campaign.symbol)!=client_id or not observed or observed['reason'] or
                        json.loads(observed['payload_json'])!=receipt):
                    raise RuntimeError('ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED')
                plan_rows=self.conn.execute("SELECT i.intent_id,i.purpose,e.payload_json FROM execution_intents i JOIN execution_events e ON i.intent_id=e.intent_id AND e.event='OUTBOX_PREPARED' WHERE i.client_order_id=? AND i.symbol=? AND i.purpose IN ('CAMPAIGN_ENTRY','CAMPAIGN_ADD_ON')",(client_id,campaign.symbol)).fetchall()
                if len(plan_rows)!=1:raise RuntimeError('R95_ORIGINAL_COMMITMENT_PLAN_UNPROVEN')
                row=plan_rows[0];event=json.loads(row['payload_json']);raw=event['payload']
                if hashlib.sha256(raw.encode()).hexdigest()!=event['sha256']:raise RuntimeError('R95_ORIGINAL_COMMITMENT_PLAN_UNPROVEN')
                envelope=json.loads(raw);plan=envelope['intent']
                if (envelope.get('schema')!='CAMPAIGN_INTENT_V1' or plan['intent_id']!=row['intent_id'] or plan['client_order_id']!=client_id or
                    plan['campaign_id']!=campaign.campaign_id or plan['symbol']!=campaign.symbol or plan['side']!=campaign.side or plan['purpose']!=row['purpose']):
                    raise RuntimeError('R95_ORIGINAL_COMMITMENT_PLAN_UNPROVEN')
                oid=canonical_id(receipt.get('actualOrderId') or receipt['orderId'],positive=True)
                prior_rows=self.conn.execute('SELECT * FROM entry_financial_trades WHERE campaign_id=? AND client_id=?',(campaign.campaign_id,client_id)).fetchall()
                if any(r['account_id']!=account_id or r['symbol']!=campaign.symbol or r['order_id']!=oid for r in prior_rows):raise RuntimeError('ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED')
                prior=[json.loads(r['payload_json']) for r in prior_rows]
                clean=[] if isinstance(rows,list) else None
                foreign=False
                for item in rows if isinstance(rows,list) else []:
                    try:c=canonical_trade(item,campaign.symbol,campaign.side,oid)
                    except (ValueError,LookupError,TypeError,ArithmeticError):clean.append(item);continue
                    old=self.conn.execute('SELECT * FROM entry_financial_trades WHERE account_id=? AND symbol=? AND trade_id=?',(account_id,campaign.symbol,c['id'])).fetchone()
                    if old is not None and (old['campaign_id']!=campaign.campaign_id or old['client_id']!=client_id):foreign=True;continue
                    clean.append(item)
                p=entry_commitment(campaign.symbol,campaign.side,oid,str(plan['quantity']),str(plan['risk_quote']),str(plan['invalidation_level']),receipt['status'],receipt['executedQty'],clean,prior)
                accepted,_,_=evaluate_trade_page(campaign.symbol,campaign.side,oid,receipt['executedQty'],clean,prior)
                for item in accepted:
                    self.conn.execute('INSERT OR IGNORE INTO entry_financial_trades VALUES(?,?,?,?,?,?,?)',(account_id,campaign.symbol,item['id'],campaign.campaign_id,client_id,oid,dump(item)))
                reason='ENTRY_TRADE_ID_CONFLICT' if foreign else ('ENTRY_TRADE_SIGNED_PAGE_UNAVAILABLE' if transport_unavailable else p['blocker'])
                if self.state_get('entry_fill_conflict:'+campaign.symbol) is not None:reason=reason or 'ENTRY_TRADE_PRIOR_CONFLICT_UNRESOLVED'
                if reason in PERMANENT_CONFLICTS:self.state_set('entry_fill_conflict:'+campaign.symbol,'RECONCILIATION_REQUIRED')
                reason=reason or ('ENTRY_TRADE_NONTERMINAL_RECONCILIATION_REQUIRED' if receipt['status'] in {'NEW','PARTIALLY_FILLED'} else '')
                projection={k:str(p[k]) for k in ('qty','pending','filled','actual','total','realized_pnl','observed_qty','unpriced_qty','unpriced_commitment')}
                projection.update(geometry_invalid=p['geometry_invalid'],trade_ids=p['ids'],commissions={k:str(v) for k,v in p['commissions'].items()})
            except (ValueError,KeyError,TypeError,ArithmeticError,RuntimeError) as e:
                reason=str(e) if isinstance(e,RuntimeError) else 'R96_ENTRY_FINANCIAL_INPUT_UNPROVEN'
            payload={'schema':'R96_ENTRY_INCREMENTAL_RESEARCH_V1','account_id':account_id,'receipt':receipt,'rows':rows,'reason':reason,'projection':projection,
                'plan':{k:str(plan[k]) for k in ('quantity','risk_quote','invalidation_level') if k in plan} if isinstance(plan,dict) else None}
            text=json.dumps(payload,sort_keys=True)
            if not self.conn.execute("SELECT 1 FROM campaign_events WHERE campaign_id=? AND event='R96_ENTRY_INCREMENTAL' AND order_id=? AND payload_json=? LIMIT 1",(campaign.campaign_id,client_id,text)).fetchone():
                self.log_campaign_event(campaign.campaign_id,'R96_ENTRY_INCREMENTAL',order_id=client_id,reason=reason or '',payload=payload)
            return payload

    def record_entry_financial_page(self,campaign,client_id,receipt,account_id,rows):
        """Immutable individual trade IDs, repeatable signed-page certification.

        Store valid obligations and conflicting raw observations before raising.
        A page cannot clear a conflict latch. No balance or position mutation.
        """
        from futures_entry_financial import evaluate_trade_page, PERMANENT_CONFLICTS
        dump=lambda x:json.dumps(x,sort_keys=True,separators=(",",":"),default=str)
        order_id=receipt.get("actualOrderId") or receipt.get("orderId")
        raw=dump(rows)
        reason=""
        proof={}
        with self.transaction():
            owner=self.get_campaign(campaign.campaign_id)
            current=self.conn.execute("SELECT * FROM entry_financial_state WHERE campaign_id=? AND client_id=?",
                (campaign.campaign_id,client_id)).fetchone()
            # Bind to the persisted, protected-stage marker, not caller tags.
            marker=json.loads(owner["tags_json"] or "{}").get("entry_fill_finalize",{}) if owner else {}
            prior_rows=self.conn.execute("SELECT * FROM entry_financial_trades WHERE campaign_id=? AND client_id=?",
                (campaign.campaign_id,client_id)).fetchall()
            accepted,page_reason,totals=evaluate_trade_page(campaign.symbol,campaign.side,order_id,
                receipt.get("executedQty"),rows,[json.loads(row["payload_json"]) for row in prior_rows])
            reason=page_reason
            if (not account_id or not owner or owner["symbol"]!=campaign.symbol or owner["side"]!=campaign.side
                    or marker.get("client_id")!=client_id or marker.get("receipt")!=receipt
                    or self.state_get("entry_client_order_id:"+campaign.symbol)!=client_id
                    or self.state_get("entry_fill_audit:"+campaign.symbol)!=client_id
                    or (current is not None and (current["account_id"]!=account_id or current["receipt_json"]!=dump(receipt)))
                    or any(row["account_id"]!=account_id for row in prior_rows)):
                reason="ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED"
            else:
                for item in accepted:
                    old=self.conn.execute("SELECT * FROM entry_financial_trades WHERE account_id=? AND symbol=? AND trade_id=?",
                        (account_id,campaign.symbol,item["id"])).fetchone()
                    if old is not None:
                        if (old["campaign_id"]!=campaign.campaign_id or old["client_id"]!=client_id or
                                old["payload_json"]!=dump(item)):
                            reason="ENTRY_TRADE_ID_CONFLICT"
                        continue
                    self.conn.execute("INSERT INTO entry_financial_trades VALUES(?,?,?,?,?,?,?)",
                        (account_id,campaign.symbol,item["id"],campaign.campaign_id,client_id,item["orderId"],dump(item)))
            # Conflicts stay latched across a later clean-looking response.
            if self.state_get("entry_fill_conflict:"+campaign.symbol) is not None and not reason:
                reason="ENTRY_FILL_PRIOR_CONFLICT_UNRESOLVED"
            if reason in PERMANENT_CONFLICTS:
                self.state_set("entry_fill_conflict:"+campaign.symbol,"RECONCILIATION_REQUIRED")
            proof={"schema":"ENTRY_TRADE_PAGE_V1","account_id":account_id,"receipt":receipt,"totals":totals,
                   "trades":accepted}
            # Keep raw contradictory and partial evidence; deduplicate exact retries.
            payload={"account_id":account_id,"receipt":receipt,"rows":json.loads(raw),"proof":proof}
            payload_text=json.dumps(payload,sort_keys=True)
            if not self.conn.execute("SELECT 1 FROM campaign_events WHERE campaign_id=? AND event='ENTRY_TRADE_PAGE' "
                    "AND order_id=? AND reason=? AND payload_json=? LIMIT 1",
                    (campaign.campaign_id,client_id,reason,payload_text)).fetchone():
                self.log_campaign_event(campaign.campaign_id,"ENTRY_TRADE_PAGE",order_id=client_id,reason=reason,payload=payload)
            if current is None or (current["account_id"]==account_id and current["receipt_json"]==dump(receipt)):
                self.conn.execute("INSERT INTO entry_financial_state VALUES(?,?,?,?,?,?) "
                    "ON CONFLICT(campaign_id,client_id) DO UPDATE SET reason=excluded.reason,proof_json=excluded.proof_json",
                    (campaign.campaign_id,client_id,account_id,dump(receipt),reason,dump(proof)))
        if reason:
            raise RuntimeError(reason)
        return proof

    def require_entry_financial_page(self,campaign,client_id,proof):
        if not self._transaction_active:
            raise RuntimeError("ENTRY_TRADE_TRANSACTION_REQUIRED")
        row=self.conn.execute("SELECT reason,proof_json FROM entry_financial_state WHERE campaign_id=? AND client_id=?",
            (campaign.campaign_id,client_id)).fetchone()
        if (row is None or row["reason"] or json.loads(row["proof_json"])!=proof or
                self.state_get("entry_fill_conflict:"+campaign.symbol) is not None):
            raise RuntimeError("ENTRY_TRADE_PAGE_CHANGED")
        rows=self.conn.execute("SELECT payload_json,account_id,symbol,order_id FROM entry_financial_trades "
            "WHERE campaign_id=? AND client_id=?",(campaign.campaign_id,client_id)).fetchall()
        from futures_entry_financial import canonical_id
        expected_order=canonical_id(proof["receipt"].get("actualOrderId") or proof["receipt"].get("orderId"),positive=True)
        if (any(r["account_id"]!=proof["account_id"] or r["symbol"]!=campaign.symbol or r["order_id"]!=expected_order for r in rows)
                or sorted((json.loads(r["payload_json"]) for r in rows),key=lambda r:int(r["id"]))!=proof["trades"]):
            raise RuntimeError("ENTRY_TRADE_PAGE_CHANGED")

    def record_account_income_window(self,account_id,start_ms,end_ms,rows):
        """Retain exact signed account postings; no conversion or campaign attribution.

        Only previously observed rows inside this same requested window must be
        present. A late new transaction may extend the immutable ledger; a changed
        transaction ID can never be repaired by a later clean-looking response.
        """
        from futures_entry_financial import canonical_id, canonical_decimal
        from daily_risk_accounting import CAPITAL_FLOW_TYPES, TRADING_INCOME_TYPES
        import re
        if not isinstance(account_id,str) or not re.fullmatch(r"[a-f0-9]{64}",account_id) or not (0<=start_ms<=end_ms):
            raise RuntimeError("ACCOUNT_INCOME_SCOPE_UNPROVEN")
        dump=lambda x:json.dumps(x,sort_keys=True,separators=(",",":"),default=str)
        reasons=set();accepted={}
        if not isinstance(rows,list):
            reasons.add("ACCOUNT_INCOME_ROW_UNPROVEN");rows_for_validation=[]
        else: rows_for_validation=rows
        for row in rows_for_validation:
            try:
                kind=row["incomeType"];asset=row["asset"]
                if not isinstance(kind,str) or not re.fullmatch(r"[A-Z0-9_]{1,80}",kind) or not isinstance(asset,str) or not re.fullmatch(r"[A-Z0-9]{1,20}",asset): raise ValueError()
                stamp=int(canonical_id(row["time"],positive=True));tid=canonical_id(row["tranId"])
                if not start_ms<=stamp<=end_ms: raise ValueError()
                symbol=row.get("symbol", "");trade_id=row.get("tradeId", "")
                if not isinstance(symbol,str) or (symbol and not re.fullmatch(r"[A-Z0-9]{1,30}",symbol)): raise ValueError()
                item={"incomeType":kind,"asset":asset,"income":canonical_decimal(row["income"],signed=True),"time":stamp,
                    "tranId":tid,"symbol":symbol,"tradeId":canonical_id(trade_id) if trade_id not in ("",None) else ""}
                key=(kind,tid);old=accepted.setdefault(key,item)
                if old!=item: reasons.add("ACCOUNT_INCOME_ID_CONFLICT")
                if asset!="USDT": reasons.add("ACCOUNT_INCOME_ASSET_UNVALUED")
                if kind not in CAPITAL_FLOW_TYPES|TRADING_INCOME_TYPES: reasons.add("ACCOUNT_INCOME_TYPE_UNPROVEN")
            except (KeyError,ValueError,TypeError,ArithmeticError): reasons.add("ACCOUNT_INCOME_ROW_UNPROVEN")
        permanent={"ACCOUNT_INCOME_ID_CONFLICT","ACCOUNT_INCOME_ROW_UNPROVEN","ACCOUNT_INCOME_TYPE_UNPROVEN","ACCOUNT_INCOME_ASSET_UNVALUED"}
        with self.transaction():
            prior=self.conn.execute("SELECT income_type,tran_id,payload_json FROM account_income_postings WHERE account_id=? AND event_ms BETWEEN ? AND ?",(account_id,start_ms,end_ms)).fetchall()
            if any((row["income_type"],row["tran_id"]) not in accepted for row in prior): reasons.add("ACCOUNT_INCOME_PAGE_INCOMPLETE")
            for (kind,tid),item in accepted.items():
                old=self.conn.execute("SELECT payload_json FROM account_income_postings WHERE account_id=? AND income_type=? AND tran_id=?",(account_id,kind,tid)).fetchone()
                if old is not None:
                    if old[0]!=dump(item):reasons.add("ACCOUNT_INCOME_ID_CONFLICT")
                else:self.conn.execute("INSERT INTO account_income_postings VALUES(?,?,?,?,?)",(account_id,kind,tid,item["time"],dump(item)))
            current=self.conn.execute("SELECT * FROM account_income_windows WHERE account_id=? AND start_ms=?",(account_id,start_ms)).fetchone()
            if current is not None:
                if current["reason"] in permanent:reasons.add(current["reason"])
                if end_ms<current["end_ms"]:reasons.add("ACCOUNT_INCOME_WINDOW_REGRESSED")
            reason=next((x for x in ("ACCOUNT_INCOME_ID_CONFLICT","ACCOUNT_INCOME_ROW_UNPROVEN","ACCOUNT_INCOME_TYPE_UNPROVEN","ACCOUNT_INCOME_ASSET_UNVALUED","ACCOUNT_INCOME_WINDOW_REGRESSED","ACCOUNT_INCOME_PAGE_INCOMPLETE") if x in reasons),"")
            if reason:
                raw=dump(rows)
                self.conn.execute("INSERT OR IGNORE INTO account_income_anomalies VALUES(?,?,?,?,?)",(account_id,start_ms,end_ms,reason,raw))
            self.conn.execute("INSERT INTO account_income_windows VALUES(?,?,?,?) ON CONFLICT(account_id,start_ms) DO UPDATE SET end_ms=MAX(end_ms,excluded.end_ms),reason=excluded.reason",(account_id,start_ms,end_ms,reason))
        if reason:raise RuntimeError(reason)

    def bind_signed_financial_identity(self, credential_id, alias_digest):
        """Bind one DB to an observed exchange account without relabeling history.

        A legacy namespace may be enrolled only by its original credential.
        A new credential may use that same namespace after a matching signed
        alias is observed. No arbitrary merge or key-hash fallback.
        """
        import re
        if not all(isinstance(v,str) and re.fullmatch(r"[a-f0-9]{64}",v) for v in (credential_id,alias_digest)):
            raise RuntimeError("FINANCIAL_ACCOUNT_IDENTITY_UNPROVEN")
        key="financial_account_binding_v1"
        conflict="financial_account_binding_conflict"
        reason=""
        with self.transaction():
            binding_raw=self.state_get(key)
            ids=set()
            for table in ("entry_financial_state","entry_financial_trades","exit_financial_state",
                          "retired_entry_orders","account_income_postings","account_income_windows",
                          "account_wallet_reconciliation"):
                ids.update(row[0] for row in self.conn.execute(f"SELECT DISTINCT account_id FROM {table}"))
            try:
                for row in self.conn.execute("SELECT value FROM bot_state WHERE key GLOB 'futures_daily_risk_model_b_snapshot:*'"):
                    old_id=json.loads(row[0])["account_fingerprint"]
                    if not isinstance(old_id,str) or not re.fullmatch(r"[a-f0-9]{64}",old_id):raise ValueError()
                    ids.add(old_id)
                binding=json.loads(binding_raw) if binding_raw is not None else None
                if binding is None and binding_raw is not None:raise ValueError()
                if binding is None:
                    legacy_activity=(self.conn.execute("SELECT 1 FROM campaigns LIMIT 1").fetchone() is not None
                        or self.conn.execute("SELECT 1 FROM trades LIMIT 1").fetchone() is not None)
                    if ids-{credential_id} or (legacy_activity and not ids):reason="FINANCIAL_ACCOUNT_LEGACY_ENROLLMENT_UNPROVEN"
                    else:binding={"schema":1,"alias_digest":alias_digest,"ledger_account_id":credential_id,
                                  "first_credential_id":credential_id,"last_credential_id":credential_id}
                else:
                    if (not isinstance(binding,dict) or binding.get("schema")!=1
                            or not all(isinstance(binding.get(k),str) and re.fullmatch(r"[a-f0-9]{64}",binding[k])
                                       for k in ("alias_digest","ledger_account_id","first_credential_id","last_credential_id"))
                            or binding["first_credential_id"]!=binding["ledger_account_id"]):raise ValueError()
                    if binding["alias_digest"]!=alias_digest:reason="FINANCIAL_ACCOUNT_ALIAS_CHANGED"
                    elif ids-{binding["ledger_account_id"]}:reason="FINANCIAL_ACCOUNT_LEDGER_NAMESPACE_CONFLICT"
                    else:binding["last_credential_id"]=credential_id
            except (KeyError,ValueError,TypeError):
                reason="FINANCIAL_ACCOUNT_BINDING_CORRUPT"
            if reason:
                if self.state_get(conflict)!=reason:
                    self.log_event("ERROR","financial_account_binding_conflict",reason,
                        {"credential_id":credential_id,"alias_digest":alias_digest})
                self.state_set(conflict,reason)
            else:
                encoded=json.dumps(binding,sort_keys=True,separators=(",",":"))
                if encoded!=binding_raw or self.state_get(conflict) is not None:
                    self.log_event("INFO","financial_account_binding_verified","SIGNED_ALIAS_BINDING",binding)
                self.state_set(key,encoded)
                self.state_delete(conflict)
        if reason:raise RuntimeError(reason)
        return binding["ledger_account_id"]

    @_db_locked
    def known_financial_observation_identity(self,credential_id):
        """Local hint for cumulative evidence only; never authorizes release."""
        if self.state_get("financial_account_binding_conflict") is not None:return None
        try:
            b=json.loads(self.state_get("financial_account_binding_v1") or "null")
            import re
            if (isinstance(b,dict) and b.get("schema")==1 and b.get("last_credential_id")==credential_id
                    and isinstance(b.get("ledger_account_id"),str) and re.fullmatch(r"[a-f0-9]{64}",b["ledger_account_id"])):
                return b["ledger_account_id"]
        except (ValueError,KeyError,TypeError,AttributeError):pass
        return None

    def record_account_wallet_reconciliation(self, account_id, day_start_ms, end_ms, account):
        """Reconcile a fresh wallet observation to the *unchanged* daily anchor.

        The first reconstructed anchor is derived from the same observation,
        not an independent balance proof. Later observations must agree with
        the durable exact income ledger. Never rebase an anchor or fabricate
        a compensating posting. No external I/O inside this transaction.
        """
        import re
        from daily_risk_accounting import UTC_DAY_MS, model_b_snapshot_is_valid
        from futures_entry_financial import canonical_decimal
        if (not isinstance(account_id,str) or not re.fullmatch(r"[a-f0-9]{64}",account_id)
                or type(day_start_ms) is not int or type(end_ms) is not int
                or day_start_ms < 0 or day_start_ms % UTC_DAY_MS
                or not day_start_ms <= end_ms < day_start_ms + UTC_DAY_MS):
            raise RuntimeError("ACCOUNT_WALLET_SCOPE_UNPROVEN")
        dump=lambda obj:json.dumps(obj,sort_keys=True,separators=(",",":"),default=str)
        proof={"schema":"WILLIAMS_ACCOUNT_WALLET_RECONCILIATION_V1",
               "account_id":account_id,"day_start_ms":day_start_ms,"end_ms":end_ms}
        reason=""
        with self.transaction():
            current=self.conn.execute("SELECT * FROM account_wallet_reconciliation WHERE account_id=? AND day_start_ms=?",
                (account_id,day_start_ms)).fetchone()
            try:
                snapshot=json.loads(self.state_get(f"futures_daily_risk_model_b_snapshot:{day_start_ms}") or "null")
                if not model_b_snapshot_is_valid(snapshot,day_start_ms=day_start_ms,account_identity=account_id):
                    raise ValueError("ACCOUNT_WALLET_ANCHOR_UNPROVEN")
                window=self.conn.execute("SELECT * FROM account_income_windows WHERE account_id=? AND start_ms=?",
                    (account_id,day_start_ms)).fetchone()
                if window is None or window["reason"] or window["end_ms"]!=end_ms:
                    raise ValueError("ACCOUNT_WALLET_INCOME_WINDOW_UNPROVEN")
                if not isinstance(account,dict) or account.get("multiAssetsMargin") is not False:
                    raise ValueError("ACCOUNT_WALLET_MODE_UNPROVEN")
                with localcontext() as ctx:
                    ctx.prec=1000
                    wallet=Decimal(canonical_decimal(account["totalWalletBalance"]))
                    upnl=Decimal(canonical_decimal(account["totalUnrealizedProfit"],signed=True))
                    equity=Decimal(canonical_decimal(account["totalMarginBalance"]))
                    anchor=Decimal(canonical_decimal(snapshot["wallet_balance_at_midnight_usdt"]))
                    rows=self.conn.execute("SELECT payload_json FROM account_income_postings WHERE account_id=? AND event_ms BETWEEN ? AND ?",
                        (account_id,day_start_ms,end_ms)).fetchall()
                    income=Decimal(0)
                    for row in rows:
                        item=json.loads(row[0])
                        if item["asset"]!="USDT":raise ValueError("ACCOUNT_WALLET_UNVALUED_ASSET")
                        income+=Decimal(canonical_decimal(item["income"],signed=True))
                    expected=anchor+income
                    residual=wallet-expected
                    anchor_end=int(snapshot["observed_window_end_ms"])
                    proof.update(wallet_usdt=str(wallet),unrealized_usdt=str(upnl),equity_usdt=str(equity),
                        anchor_wallet_usdt=str(anchor),anchor_observation_end_ms=anchor_end,
                        income_usdt=str(income),income_rows=len(rows),expected_wallet_usdt=str(expected),
                        residual_usdt=str(residual),evidence="DERIVED_BASELINE" if end_ms==anchor_end else "ANCHORED_WINDOW")
                    if end_ms<anchor_end:reason="ACCOUNT_WALLET_WINDOW_BEFORE_ANCHOR"
                    elif wallet+upnl!=equity:reason="ACCOUNT_WALLET_EQUITY_MISMATCH"
                    elif residual!=0:reason="ACCOUNT_WALLET_POSTINGS_MISMATCH"
            except (KeyError,ValueError,TypeError,ArithmeticError) as exc:
                message=str(exc)
                reason=message if message.startswith("ACCOUNT_WALLET_") else "ACCOUNT_WALLET_OBSERVATION_UNPROVEN"
            # Never let an older read overwrite a newer reconciliation. A
            # same-time contradictory observation must require a newer proof.
            if current is not None and end_ms<current["end_ms"]:
                reason="ACCOUNT_WALLET_WINDOW_REGRESSED"
                self.conn.execute("INSERT OR IGNORE INTO account_wallet_reconciliation_events VALUES(?,?,?,?,?)",
                    (account_id,day_start_ms,end_ms,dump(proof),reason))
                return reason
            if (current is not None and end_ms==current["end_ms"] and current["proof_json"]!=dump(proof)):
                reason="ACCOUNT_WALLET_SAME_WINDOW_CONFLICT"
            if current is not None and end_ms==current["end_ms"] and current["reason"]:
                reason=reason or current["reason"]
            self.conn.execute("INSERT INTO account_wallet_reconciliation VALUES(?,?,?,?,?) "
                "ON CONFLICT(account_id,day_start_ms) DO UPDATE SET end_ms=excluded.end_ms,proof_json=excluded.proof_json,reason=excluded.reason",
                (account_id,day_start_ms,end_ms,dump(proof),reason))
            self.conn.execute("INSERT OR IGNORE INTO account_wallet_reconciliation_events VALUES(?,?,?,?,?)",
                (account_id,day_start_ms,end_ms,dump(proof),reason))
        return reason

    def record_exit_financial_page(self, campaign, order, account_id, rows):
        """Immutable terminal exit trade observations, sharing the entry ID namespace."""
        from futures_entry_financial import canonical_exit_receipt, evaluate_trade_page, PERMANENT_CONFLICTS
        dump=lambda x: json.dumps(x,sort_keys=True,separators=(",",":"),default=str)
        cid=str(order.get("clientOrderId", ""))
        side="SELL" if campaign.side=="BUY" else "BUY"
        receipt={"symbol":order.get("symbol"),"side":order.get("side"),"clientOrderId":cid,
                 "orderId":str(order.get("orderId", "")),"status":str(order.get("status", "")).upper()}
        try:
            receipt=canonical_exit_receipt(order)
        except (KeyError,ValueError,TypeError,ArithmeticError):
            receipt["actualOrderId"]=str(order.get("actualOrderId") or order.get("orderId"))
            receipt["executedQty"]=str(order.get("executedQty"))
        with self.transaction():
            owner=self.get_campaign(campaign.campaign_id)
            owned=self.conn.execute("SELECT * FROM campaign_orders WHERE client_order_id=? ORDER BY id DESC LIMIT 1",(cid,)).fetchone()
            old=self.conn.execute("SELECT * FROM exit_financial_state WHERE campaign_id=? AND client_id=?",(campaign.campaign_id,cid)).fetchone()
            prior=self.conn.execute("SELECT * FROM entry_financial_trades WHERE campaign_id=? AND client_id=?",(campaign.campaign_id,cid)).fetchall()
            accounts={x[0] for x in self.conn.execute("SELECT DISTINCT account_id FROM entry_financial_state WHERE campaign_id=?",(campaign.campaign_id,))}
            valid=(bool(account_id and cid and owner and owned) and owner["symbol"]==campaign.symbol and owner["side"]==campaign.side
                and owned["campaign_id"]==campaign.campaign_id and owned["symbol"]==campaign.symbol and owned["side"]==side
                and owned["purpose"] in {"PROTECTION","CAMPAIGN_TRAIL","CAMPAIGN_EXIT"}
                and (not owned["order_id"] or str(owned["order_id"])==receipt["orderId"])
                and receipt["symbol"]==campaign.symbol and receipt["side"]==side
                and receipt["status"] in {"FILLED","CANCELED","CANCELLED","EXPIRED","EXPIRED_IN_MATCH"}
                and (not accounts or accounts=={account_id}) and (old is None or old["account_id"]==account_id))
            accepted,reason,totals=evaluate_trade_page(campaign.symbol,side,receipt["actualOrderId"],receipt["executedQty"],rows,
                [json.loads(x["payload_json"]) for x in prior])
            if not valid or any(x["account_id"]!=account_id for x in prior):
                reason="ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED"
            else:
                for item in accepted:
                    stored=self.conn.execute("SELECT * FROM entry_financial_trades WHERE account_id=? AND symbol=? AND trade_id=?",(account_id,campaign.symbol,item["id"])).fetchone()
                    if stored is not None:
                        if stored["campaign_id"]!=campaign.campaign_id or stored["client_id"]!=cid or stored["payload_json"]!=dump(item):
                            reason="ENTRY_TRADE_ID_CONFLICT"
                        continue
                    self.conn.execute("INSERT INTO entry_financial_trades VALUES(?,?,?,?,?,?,?)",(account_id,campaign.symbol,item["id"],campaign.campaign_id,cid,item["orderId"],dump(item)))
                if old is not None and old["receipt_json"]!=dump(receipt):
                    reason="EXIT_TRADE_TERMINAL_RECEIPT_CHANGED"
            permanent=PERMANENT_CONFLICTS | {"EXIT_TRADE_TERMINAL_RECEIPT_CHANGED","EXIT_TRADE_PRIOR_CONFLICT"}
            if old is not None and old["reason"] in permanent: reason=old["reason"]
            if reason in permanent:
                self.state_set("exit_financial_conflict:"+campaign.symbol,"RECONCILIATION_REQUIRED")
            elif self.state_get("exit_financial_conflict:"+campaign.symbol) is not None:
                reason=reason or "EXIT_TRADE_PRIOR_CONFLICT"
            proof={"schema":"EXIT_TRADE_PAGE_V1","account_id":account_id,"receipt":receipt,"totals":totals,"trades":accepted}
            payload={"receipt":receipt,"account_id":account_id,"rows":rows,"proof":proof}
            if not self.conn.execute("SELECT 1 FROM campaign_events WHERE campaign_id=? AND event='EXIT_TRADE_PAGE' AND order_id=? AND reason=? AND payload_json=? LIMIT 1",(campaign.campaign_id,cid,reason,json.dumps(payload,sort_keys=True,default=str))).fetchone():
                self.log_campaign_event(campaign.campaign_id,"EXIT_TRADE_PAGE",order_id=cid,reason=reason,payload=payload)
            if old is None:
                self.conn.execute("INSERT INTO exit_financial_state VALUES(?,?,?,?,?,?,0)",(campaign.campaign_id,cid,account_id,dump(receipt),reason,dump(proof)))
            elif not old["applied"]:
                self.conn.execute("UPDATE exit_financial_state SET reason=?,proof_json=? WHERE campaign_id=? AND client_id=?",(reason,dump(proof),campaign.campaign_id,cid))
            else:
                # An applied receipt may be re-read after a truncated page.
                # Only the exact original proof can clear a retryable block.
                if not reason and old["proof_json"]!=dump(proof):
                    reason="EXIT_TRADE_TERMINAL_RECEIPT_CHANGED"
                    self.state_set("exit_financial_conflict:"+campaign.symbol,"RECONCILIATION_REQUIRED")
                    self.log_campaign_event(campaign.campaign_id,"EXIT_TRADE_APPLIED_PROOF_CONFLICT",order_id=cid,reason=reason,payload=payload)
                self.conn.execute("UPDATE exit_financial_state SET reason=? WHERE campaign_id=? AND client_id=?",(reason,campaign.campaign_id,cid))
        if reason: raise RuntimeError(reason)
        return proof

    def consume_exit_financial_page(self,campaign,proof):
        """The financial posting and campaign/risk journal share one transaction."""
        if not self._transaction_active: raise RuntimeError("EXIT_TRADE_TRANSACTION_REQUIRED")
        cid=proof["receipt"]["clientOrderId"]
        row=self.conn.execute("SELECT * FROM exit_financial_state WHERE campaign_id=? AND client_id=?",(campaign.campaign_id,cid)).fetchone()
        stored=self.conn.execute("SELECT * FROM entry_financial_trades WHERE campaign_id=? AND client_id=?",(campaign.campaign_id,cid)).fetchall()
        if (row is None or row["reason"] or row["applied"] or json.loads(row["proof_json"])!=proof
                or self.state_get("exit_financial_conflict:"+campaign.symbol) is not None
                or any(x["account_id"]!=proof["account_id"] or x["order_id"]!=proof["receipt"]["actualOrderId"] or x["symbol"]!=campaign.symbol for x in stored)
                or sorted((json.loads(x["payload_json"]) for x in stored),key=lambda x:int(x["id"]))!=proof["trades"]):
            raise RuntimeError("EXIT_TRADE_PAGE_CHANGED_OR_APPLIED")
        self.conn.execute("UPDATE exit_financial_state SET applied=1 WHERE campaign_id=? AND client_id=?",(campaign.campaign_id,cid))
        self._schedule_retired_financial_recheck("EXIT",campaign.campaign_id,cid,proof["account_id"],campaign.symbol)

    def _schedule_retired_financial_recheck(self,kind,campaign_id,client_id,account_id,symbol):
        """Enroll new retirements atomically. No retrospective proof is inferred.

        60 s initial/normal interval, 24 h observation window, 180 s lease.
        An unresolved observation survives the window and is never expired.
        These are bounded diagnostic scheduling choices, not trading limits.
        """
        import time
        if not self._transaction_active or kind not in {"ENTRY","EXIT"}:
            raise RuntimeError("RETIRED_RECHECK_TRANSACTION_REQUIRED")
        now=int(time.time()*1000)
        self.conn.execute("INSERT INTO retired_financial_rechecks(kind,campaign_id,client_id,account_id,symbol,retired_at_ms,next_due_ms,monitor_until_ms) VALUES(?,?,?,?,?,?,?,?)",
            (kind,campaign_id,client_id,account_id,symbol,now,now+60000,now+86400000))

    def claim_retired_financial_recheck(self,now_ms):
        """One read-only job; persist the admission fence BEFORE any GET."""
        import uuid
        if type(now_ms) is not int or now_ms<=0:raise ValueError("retired recheck time")
        with self.transaction():
            # At most one outstanding leased observer per database. A crash
            # leaves its fence until a subsequent observer completes the job.
            if self.conn.execute("SELECT 1 FROM retired_financial_rechecks WHERE lease_until_ms>? LIMIT 1",(now_ms,)).fetchone():return None
            row=self.conn.execute("SELECT * FROM retired_financial_rechecks WHERE next_due_ms<=? AND lease_until_ms<=? "
                "AND (reason!='' OR monitor_until_ms>=?) ORDER BY (reason!='') DESC,next_due_ms,kind,campaign_id,client_id LIMIT 1",
                (now_ms,now_ms,now_ms)).fetchone()
            if row is None:return None
            token=uuid.uuid4().hex
            self.conn.execute("UPDATE retired_financial_rechecks SET lease_token=?,lease_until_ms=?,reason=? WHERE kind=? AND campaign_id=? AND client_id=?",
                (token,now_ms+180000,"RECHECK_IN_PROGRESS",row["kind"],row["campaign_id"],row["client_id"]))
            return {**dict(row),"lease_token":token,"lease_until_ms":now_ms+180000,"claimed_at_ms":now_ms}

    def finish_retired_financial_recheck(self,claim,now_ms,reason):
        """CAS on lease identity; old completions cannot release a newer fence."""
        if type(now_ms) is not int or now_ms<=0 or not isinstance(reason,str):raise ValueError("retired recheck completion")
        with self.transaction():
            row=self.conn.execute("SELECT * FROM retired_financial_rechecks WHERE kind=? AND campaign_id=? AND client_id=?",
                (claim["kind"],claim["campaign_id"],claim["client_id"])).fetchone()
            if row is None or row["lease_token"]!=claim["lease_token"] or not row["lease_token"] or not claim["claimed_at_ms"]<=now_ms<row["lease_until_ms"]:
                return False
            if reason or claim.get("reason") not in ("",None):
                self.log_campaign_event(row["campaign_id"],"RETIRED_FINANCIAL_RECHECK",order_id=row["client_id"],
                    reason=reason,payload={"kind":row["kind"],"checked_at_ms":now_ms,"previous_reason":claim.get("reason")})
            self.conn.execute("UPDATE retired_financial_rechecks SET lease_token='',lease_until_ms=0,reason=?,next_due_ms=?,last_checked_ms=? "
                "WHERE kind=? AND campaign_id=? AND client_id=?",
                (reason,now_ms+(300000 if reason else 60000),now_ms,row["kind"],row["campaign_id"],row["client_id"]))
            return True

    def compare_retired_entry_receipt(self,campaign,client_id,account_id,order):
        """Read-only financial recheck; never take over an active entry latch."""
        from futures_entry_financial import canonical_decimal
        reason="";fields={}
        try:
            fields={k:str(order.get(k,"")) for k in ("symbol","side","clientOrderId","orderId","actualOrderId","status")}
            fields["status"]=fields["status"].upper().replace("CANCELLED","CANCELED")
            fields["executedQty"]=canonical_decimal(order.get("executedQty",order.get("cumQty")))
            fields["avgPrice"]=canonical_decimal(order.get("avgPrice","0"))
        except (ValueError,TypeError,ArithmeticError,AttributeError):reason="RETIRED_ENTRY_RECEIPT_UNPROVEN"
        with self.transaction():
            archived=self.conn.execute("SELECT * FROM retired_entry_orders WHERE campaign_id=? AND client_id=?",(campaign.campaign_id,client_id)).fetchone()
            if archived is None or archived["account_id"]!=account_id or archived["symbol"]!=campaign.symbol or archived["side"]!=campaign.side:
                reason="RETIRED_ENTRY_ACCOUNT_OR_OWNER_CHANGED"
            elif not reason and json.loads(archived["receipt_json"])!=fields:
                reason="RETIRED_ENTRY_TERMINAL_RECEIPT_CHANGED"
            if reason:
                self.state_set("entry_fill_conflict:"+campaign.symbol,"RECONCILIATION_REQUIRED")
                self.log_campaign_event(campaign.campaign_id,"RETIRED_ENTRY_RECEIPT_CONFLICT",order_id=client_id,reason=reason,payload={"order":order,"observed":fields})
        if reason:raise RuntimeError(reason)
        return fields

    def verify_retired_entry_trade_page(self,campaign,client_id,account_id,receipt,rows):
        """Compare a complete signed page with the frozen posted proof.

        Conflicting raw evidence is retained; no historical PnL or risk is
        adjusted, and no active entry pointer is consumed by this observer.
        """
        from futures_entry_financial import evaluate_trade_page,PERMANENT_CONFLICTS
        reason="";proof=None
        with self.transaction():
            archived=self.conn.execute("SELECT * FROM retired_entry_orders WHERE campaign_id=? AND client_id=?",(campaign.campaign_id,client_id)).fetchone()
            state=self.conn.execute("SELECT * FROM entry_financial_state WHERE campaign_id=? AND client_id=?",(campaign.campaign_id,client_id)).fetchone()
            stored=self.conn.execute("SELECT * FROM entry_financial_trades WHERE campaign_id=? AND client_id=?",(campaign.campaign_id,client_id)).fetchall()
            if (archived is None or archived["account_id"]!=account_id or json.loads(archived["receipt_json"])!=receipt
                    or state is None or state["account_id"]!=account_id or state["reason"]
                    or any(row["account_id"]!=account_id for row in stored)):
                reason="RETIRED_ENTRY_FINANCIAL_OWNER_UNPROVEN"
            else:
                accepted,reason,totals=evaluate_trade_page(campaign.symbol,campaign.side,receipt.get("actualOrderId") or receipt.get("orderId"),
                    receipt.get("executedQty"),rows,[json.loads(row["payload_json"]) for row in stored])
                proof={"schema":"ENTRY_TRADE_PAGE_V1","account_id":account_id,"receipt":receipt,"totals":totals,"trades":accepted}
                if not reason and json.loads(state["proof_json"])!=proof:reason="RETIRED_ENTRY_FINANCIAL_PROOF_CHANGED"
            if reason:
                if reason in PERMANENT_CONFLICTS or reason.startswith("RETIRED_ENTRY_"):
                    self.state_set("entry_fill_conflict:"+campaign.symbol,"RECONCILIATION_REQUIRED")
                self.log_campaign_event(campaign.campaign_id,"RETIRED_ENTRY_TRADE_RECHECK",order_id=client_id,reason=reason,payload={"rows":rows,"proof":proof})
        if reason:raise RuntimeError(reason)
        return proof

    def require_entry_retirement_without_fill(self,campaign,client_id,receipt):
        """The signed terminal-zero observation and pointer must still agree.

        Called in the same writer transaction as the release, never before it.
        An intervening observation of a positive fill wins over cancellation.
        """
        if (not self._transaction_active or
                self.state_get("entry_client_order_id:"+campaign.symbol)!=client_id or
                self.state_get("entry_fill_audit:"+campaign.symbol) is not None or
                self.state_get("entry_fill_conflict:"+campaign.symbol) is not None or
                receipt.get("status") not in {"CANCELED","EXPIRED","EXPIRED_IN_MATCH","REJECTED"} or
                receipt.get("executedQty")!="0"):
            raise RuntimeError("ENTRY_RETIREMENT_WITHOUT_FILL_UNPROVEN")
        row=self.conn.execute("SELECT reason,payload_json FROM campaign_events WHERE campaign_id=? "
            "AND event='ENTRY_FILL_OBSERVATION' AND order_id=? ORDER BY id DESC LIMIT 1",
            (campaign.campaign_id,client_id)).fetchone()
        if row is None or row["reason"] or row["payload_json"]!=json.dumps(receipt,sort_keys=True):
            raise RuntimeError("ENTRY_RETIREMENT_WITHOUT_FILL_UNPROVEN")

    def r97_retained_commitment_view(self):
        """One writer-locked read of retained entry obligations, not a release certificate.

        Rebuild from immutable outbox plans and owned signed receipts/trades;
        do not trust cached projections or sum a reservation and its fills twice.
        Ambiguous exits retain the original filled commitments. Legacy or
        incomplete evidence is reported separately and never authorizes risk.
        """
        import hashlib
        from fractions import Fraction as F
        from futures_entry_financial import entry_commitment, canonical_id, canonical_decimal
        if not self._transaction_active:
            raise RuntimeError('QUOTE_RISK_LEDGER_TRANSACTION_REQUIRED')
        orders=[]; blockers=set(); known=F(0); legacy=F(0); retained=F(0)
        # R98: enumerate durable owners and outbox evidence, not just live UI
        # rows or symbol-scoped pointers. Closed is not a release certificate.
        owners={r['campaign_id']:dict(r) for r in self.conn.execute('SELECT * FROM campaigns')}
        from collections import defaultdict
        # All rows are read under the existing BEGIN IMMEDIATE. No persistent
        # cache and no cross-transaction reuse of an admission decision.
        plans_by_owner={}; orphan_plan_budget=F(0); terminal_retained=F(0)
        plans_by_symbol_client=defaultdict(list)
        evidence_ids=defaultdict(set)
        by_key={}; by_owner={}
        for table in ('entry_financial_trades','entry_financial_state','retired_entry_orders','exit_financial_state','retired_financial_rechecks'):
            keyed=defaultdict(list); owned=defaultdict(list)
            for row in self.conn.execute(f'SELECT * FROM {table}'):
                c=row['campaign_id']; cid=row['client_id']
                keyed[c,cid].append(row); owned[c].append(row)
                if c not in owners: blockers.add('R98_ORPHAN_FINANCIAL_OWNER:'+table+':'+c)
                if table in ('entry_financial_trades','entry_financial_state','retired_entry_orders') and cid:
                    evidence_ids[c].add(cid)
            by_key[table]=keyed; by_owner[table]=owned
        observations_by_key=defaultdict(list); late_events=defaultdict(list); allocation_unresolved=set()
        for row in self.conn.execute("SELECT campaign_id,order_id,event,reason,payload_json FROM campaign_events WHERE event IN ('ENTRY_FILL_OBSERVATION','RETIRED_ENTRY_RECEIPT_CONFLICT','R97_EXIT_ALLOCATION_UNRESOLVED') ORDER BY id"):
            c=row['campaign_id']; cid=row['order_id']
            if row['event']=='ENTRY_FILL_OBSERVATION':
                if cid:evidence_ids[c].add(cid)
                observations_by_key[c,cid].append(row)
            elif row['event']=='RETIRED_ENTRY_RECEIPT_CONFLICT': late_events[c,cid].append(row)
            else: allocation_unresolved.add(c)
        pointers={r['key']:r['value'] for r in self.conn.execute("SELECT key,value FROM bot_state WHERE key GLOB 'entry_client_order_id:*'")}
        # Exit proofs share the trade-ID namespace. Do not treat a proven
        # exit as an entry, but never hide a contradictory role assignment.
        exit_orders=defaultdict(list)
        for row in self.conn.execute("SELECT campaign_id,client_order_id,symbol,side,purpose,order_id FROM campaign_orders WHERE purpose IN ('PROTECTION','CAMPAIGN_TRAIL','CAMPAIGN_EXIT') ORDER BY id"):
            exit_orders[row['campaign_id'],row['client_order_id']].append(row)

        plan_keys=set()
        for r in self.conn.execute("SELECT i.intent_id,i.symbol,i.side,i.client_order_id,i.purpose,e.payload_json FROM execution_intents i LEFT JOIN execution_events e ON i.intent_id=e.intent_id AND e.event='OUTBOX_PREPARED' WHERE i.purpose IN ('CAMPAIGN_ENTRY','CAMPAIGN_ADD_ON')"):
            if r['payload_json'] is not None: plans_by_symbol_client[r['symbol'],r['client_order_id']].append(r)
            try:
                outer=json.loads(r['payload_json']); raw=outer['payload']; env=json.loads(raw); plan=env['intent']
                if hashlib.sha256(raw.encode()).hexdigest()!=outer['sha256'] or env['schema']!='CAMPAIGN_INTENT_V1': raise ValueError('digest/schema')
                if any(plan.get(k)!=r[k] for k in ('intent_id','symbol','side','client_order_id','purpose')): raise ValueError('identity')
                c=plan['campaign_id']; cid=plan['client_order_id']; budget=F(canonical_decimal(str(plan['risk_quote']),positive=True))
                if not c or not cid: raise ValueError('missing owner')
                key=(c,cid)
                if key in plan_keys: raise ValueError('duplicate plan')
                plan_keys.add(key)
                if c not in owners:
                    orphan_plan_budget+=budget; blockers.add('R98_ORPHAN_PLAN:'+c+':'+cid)
                else:
                    plans_by_owner.setdefault(c,set()).add(cid)
            except (ArithmeticError,ValueError,TypeError,KeyError,AttributeError) as exc:
                blockers.add('R98_OUTBOX_UNPROVEN:'+str(r['intent_id'])+':'+str(exc))
        for owner in owners.values():
            c=owner['campaign_id']; symbol=owner['symbol']; side=owner['side']
            terminal=owner['state'] in {'CLOSED','FLAT'}
            try:
                old=F(self._bounded_quote_decimal(owner['open_risk_quote']))+F(self._bounded_quote_decimal(owner['pending_risk_quote']))
            except (ArithmeticError,ValueError,TypeError):
                old=F(0); blockers.add('R98_LEGACY_AMOUNT_UNKNOWN:'+c)
            legacy+=old; campaign_total=F(0)
            ids=set(evidence_ids[c]); ids.update(plans_by_owner.get(c,set()))
            for cid in list(ids):
                exits=by_key['exit_financial_state'][c,cid]
                if not exits: continue
                roles=exit_orders[c,cid]
                entry_evidence=((c,cid) in plan_keys or bool(observations_by_key[c,cid]) or
                    bool(by_key['entry_financial_state'][c,cid]) or bool(by_key['retired_entry_orders'][c,cid]) or
                    bool(plans_by_symbol_client[symbol,cid]))
                trades=by_key['entry_financial_trades'][c,cid]
                try:
                    if len(exits)!=1 or entry_evidence or not roles: raise ValueError('ambiguous role')
                    exit_row=exits[0]; receipt=json.loads(exit_row['receipt_json'])
                    opposite='SELL' if side=='BUY' else 'BUY'
                    if any(receipt.get(k)!=v for k,v in {'symbol':symbol,'side':opposite,'clientOrderId':cid}.items()):raise ValueError('exit receipt owner')
                    if any(r['symbol']!=symbol or r['side']!=opposite or (r['order_id'] and str(r['order_id'])!=receipt['orderId']) for r in roles):raise ValueError('exit order owner')
                    if any(t['account_id']!=exit_row['account_id'] or t['symbol']!=symbol or t['order_id']!=receipt['actualOrderId'] or json.loads(t['payload_json']).get('side')!=opposite for t in trades):raise ValueError('exit trade owner')
                    ids.remove(cid)
                except (ArithmeticError,ValueError,TypeError,KeyError,AttributeError):
                    blockers.add('R99_EXIT_ENTRY_ROLE_UNPROVEN:'+c+':'+cid)
            # A symbol may have a new campaign after an old one was retired.
            # Attach the pointer only to its known owner; otherwise flag it.
            pending_id=pointers.get('entry_client_order_id:'+symbol)
            if pending_id and (c,pending_id) not in plan_keys:
                if not terminal and not any(cid==pending_id for _,cid in plan_keys):
                    blockers.add('R98_PENDING_POINTER_OWNER_UNPROVEN:'+symbol+':'+pending_id)
                    ids.add(pending_id)
                pending_id=None
            if not ids and old: blockers.add('R97_LEGACY_COMMITMENT_UNPROVEN:'+c)
            for cid in sorted(ids):
                budget=None
                try:
                    plans=plans_by_symbol_client[symbol,cid]
                    if len(plans)!=1: raise ValueError('plan count')
                    row=plans[0]; outer=json.loads(row['payload_json']); raw=outer['payload']
                    if hashlib.sha256(raw.encode()).hexdigest()!=outer['sha256']: raise ValueError('plan digest')
                    envelope=json.loads(raw); plan=envelope['intent']
                    if envelope.get('schema')!='CAMPAIGN_INTENT_V1' or any(plan.get(k)!=v for k,v in {'intent_id':row['intent_id'],'purpose':row['purpose'],'client_order_id':cid,'campaign_id':c,'symbol':symbol,'side':side}.items()): raise ValueError('plan owner')
                    budget=F(canonical_decimal(str(plan['risk_quote']),positive=True))
                    events=observations_by_key[c,cid]
                    retired=next(iter(by_key['retired_entry_orders'][c,cid]),None)
                    financial=next(iter(by_key['entry_financial_state'][c,cid]),None)
                    stored=by_key['entry_financial_trades'][c,cid]
                    if not events and not retired and not stored and not financial:
                        part={'pending':budget,'filled':F(0),'total':budget,'blocker':'R97_PENDING_ORDER_OBSERVATION_UNPROVEN'}
                    else:
                        if retired and (retired['symbol']!=symbol or retired['side']!=side): raise ValueError('retired owner')
                        receipts=[json.loads(r['payload_json']) for r in events]
                        if retired: receipts.append(json.loads(retired['receipt_json']))
                        if not receipts: raise ValueError('observation missing')
                        if any(r.get('symbol')!=symbol or r.get('side')!=side or r.get('clientOrderId')!=cid for r in receipts): raise ValueError('receipt owner')
                        receipt=receipts[-1];status=receipt['status']; conflict=any(r['reason'] for r in events)
                        # A retired zero-fill certificate is superseded as a
                        # risk-release witness by a contradictory late receipt.
                        # Retain the immutable certificate, but don't treat it
                        # as a current authoritative zero.
                        late=late_events[c,cid]
                        if late:
                            conflict=True
                            blockers.add('R98_RETIRED_ENTRY_RECEIPT_CONFLICT:'+cid)
                            for item in late:
                                try:
                                    obs=json.loads(item['payload_json'])['observed']
                                    if any(obs.get(k)!=v for k,v in {'symbol':symbol,'side':side,'clientOrderId':cid}.items()): raise ValueError('late receipt identity')
                                    canonical_decimal(obs['executedQty'])
                                    receipts.append(obs)
                                except (ArithmeticError,ValueError,TypeError,KeyError,AttributeError):
                                    blockers.add('R98_LATE_RECEIPT_UNPRICED:'+cid)
                        observed=max(F(canonical_decimal(r['executedQty'])) for r in receipts)
                        accounts={r['account_id'] for r in stored}
                        if retired: accounts.add(retired['account_id'])
                        if financial: accounts.add(financial['account_id'])
                        if len(accounts)>1 or any(not a for a in accounts): raise ValueError('account binding')
                        if retired and not observed and not stored and not conflict and status in {'CANCELED','EXPIRED','EXPIRED_IN_MATCH','REJECTED'}:
                            part={'pending':F(0),'filled':F(0),'total':F(0),'blocker':None}
                        else:
                            if not observed and not stored:
                                part={'pending':budget,'filled':F(0),'total':budget,'blocker':'R97_PENDING_ORDER_OBSERVATION_UNPROVEN'}
                            else:
                                observed_receipt=max(receipts,key=lambda r:F(canonical_decimal(r['executedQty'])))
                                oid=canonical_id(observed_receipt.get('actualOrderId') or observed_receipt['orderId'],positive=True)
                                if any(r['symbol']!=symbol or r['order_id']!=oid for r in stored): raise ValueError('trade owner')
                                # Only an owned retired order and complete financial certificate
                                # may release a terminal remainder. A contradiction retains it.
                                final=bool(retired and financial and not financial['reason'] and not conflict and json.loads(financial['receipt_json'])==receipt)
                                if not final and status in {'FILLED','CANCELED','EXPIRED','EXPIRED_IN_MATCH','REJECTED'}:status='UNKNOWN'
                                signed=[json.loads(r['payload_json']) for r in stored]
                                part=entry_commitment(symbol,side,oid,str(plan['quantity']),str(plan['risk_quote']),str(plan['invalidation_level']),status,observed_receipt['executedQty'],signed)
                                if conflict:part['blocker']='ENTRY_FILL_PRIOR_CONFLICT_UNRESOLVED'
                                if cid==pending_id:part['blocker']=part['blocker'] or 'ENTRY_TRADE_NONTERMINAL_RECONCILIATION_REQUIRED'
                    if part['blocker']: blockers.add(part['blocker']+':'+cid)
                    campaign_total+=part['total'];orders.append({'campaign_id':c,'client_id':cid,'pending':part['pending'],'filled':part['filled'],'total':part['total'],'blocker':part['blocker'],'lots':part.get('lots',[])})
                except (ArithmeticError,ValueError,TypeError,KeyError,RuntimeError,AttributeError) as exc:
                    blockers.add('R97_ENTRY_EVIDENCE_UNPROVEN:'+cid+':'+str(exc))
                    if budget is not None:
                        campaign_total+=budget
                        orders.append({'campaign_id':c,'client_id':cid,'pending':budget,'filled':F(0),'total':budget,'blocker':'R98_UNCLASSIFIED_PLAN_BUDGET','lots':[]})
            if c in allocation_unresolved:blockers.add('R97_TRANCHE_ALLOCATION_UNRESOLVED:'+c)
            if campaign_total<old: blockers.add('R97_LEGACY_OR_UNRECONCILED_REMAINDER:'+c)
            envelope=max(old,campaign_total)
            if terminal and envelope:
                terminal_retained+=envelope
                blockers.add('R98_TERMINAL_RELEASE_UNQUALIFIED:'+c)
            if any(not r['applied'] or r['reason'] for r in by_owner['exit_financial_state'][c]):
                blockers.add('R98_EXIT_FINANCIAL_UNRESOLVED:'+c)
            if any(r['reason'] for r in by_owner['retired_financial_rechecks'][c]):
                blockers.add('R98_RETIRED_RECHECK_UNRESOLVED:'+c)
            known+=campaign_total;retained+=envelope
        retained+=orphan_plan_budget
        return {'orders':orders,'known':known,'legacy':legacy,'retained':retained,
                'terminal_retained':terminal_retained,'orphan_plan_budget':orphan_plan_budget,
                'blockers':sorted(blockers)}

    def _r99_closure_source(self, campaign_id):
        """Versioned contents of the existing financial journal, not a new ledger."""
        import hashlib
        if not self._transaction_active:
            raise RuntimeError('QUOTE_RISK_LEDGER_TRANSACTION_REQUIRED')
        owner=self.get_campaign(campaign_id)
        if owner is None: raise ValueError('owner missing')
        data={'owner':dict(owner)}
        for table in ('entry_financial_trades','entry_financial_state','retired_entry_orders','exit_financial_state','retired_financial_rechecks','campaign_orders','campaign_events'):
            sql=f'SELECT * FROM {table} WHERE campaign_id=?'
            if table=='campaign_events':sql+=" AND event NOT IN ('R99_CLOSURE_WITNESS','R100_RECONCILIATION_CERTIFICATE')"
            data[table]=sorted((dict(r) for r in self.conn.execute(sql,(campaign_id,))),key=lambda r:json.dumps(r,sort_keys=True))
        data['outbox']=[dict(r) for r in self.conn.execute("SELECT i.intent_id,i.status,i.client_order_id,i.purpose,e.payload_json FROM execution_intents i LEFT JOIN execution_events e ON i.intent_id=e.intent_id AND e.event='OUTBOX_PREPARED' WHERE i.symbol=? AND i.purpose IN ('CAMPAIGN_ENTRY','CAMPAIGN_ADD_ON') ORDER BY i.intent_id,e.id",(owner['symbol'],))]
        # Binding and unresolved symbol-scoped flags are part of the proof.
        keys=['financial_account_binding_v1','financial_account_binding_conflict']+[p+owner['symbol'] for p in ('entry_client_order_id:','entry_fill_audit:','entry_fill_conflict:','exit_client_order_id:','exit_financial_conflict:','position_state:')]
        data['state']={k:self.state_get(k) for k in keys}
        account_ids={r['account_id'] for t in ('entry_financial_state','exit_financial_state','retired_entry_orders') for r in data[t]}
        for table in ('account_income_windows','account_income_postings','account_income_anomalies','account_wallet_reconciliation'):
            data[table]=sorted((dict(r) for aid in sorted(account_ids) for r in self.conn.execute(f'SELECT * FROM {table} WHERE account_id=?',(aid,))),key=lambda r:json.dumps(r,sort_keys=True))
        digest=hashlib.sha256(json.dumps(data,sort_keys=True,separators=(',',':'),allow_nan=False).encode()).hexdigest()
        return data,digest

    def record_r99_closure_witness(self, campaign_id, flat_observation):
        """Persist a historical exposure closure witness, never a release permit.

        Quantity and fees are rederived from the existing certified signed pages.
        Account-level income does not prove campaign-level funding completeness.
        The flat observation is supplied by the existing signed read at final exit.
        """
        import hashlib
        from fractions import Fraction as F
        from collections import defaultdict
        from futures_entry_financial import evaluate_trade_page
        source,digest=self._r99_closure_source(campaign_id)
        owner=source['owner']; symbol=owner['symbol']; side=owner['side']; opposite='SELL' if side=='BUY' else 'BUY'
        errors=[]; entry=F(0); closed=F(0); fees=defaultdict(F); pnl=F(0); sequence=[]; page_ids=[]
        try:
            if owner['state']!='CLOSED' or F(str(owner['position_qty']))!=0:raise ValueError('local closure')
            if flat_observation.get('symbol')!=symbol or flat_observation.get('positionSide')!='BOTH' or F(str(flat_observation['positionAmt']))!=0:raise ValueError('flat observation')
            binding=json.loads(source['state']['financial_account_binding_v1']); aid=binding['ledger_account_id']
            if not aid or any(v is not None for k,v in source['state'].items() if k not in ('financial_account_binding_v1','position_state:'+symbol)):raise ValueError('account or unresolved pointer')
            if any(r['reason'] for r in source['retired_financial_rechecks']):raise ValueError('retired reconciliation')
            if any(r['reason'] and r['event'] in ('RETIRED_ENTRY_RECEIPT_CONFLICT','RETIRED_ENTRY_TRADE_RECHECK','EXIT_TRADE_APPLIED_PROOF_CONFLICT','RETIRED_FINANCIAL_RECHECK') for r in source['campaign_events']):raise ValueError('historical conflict')
            plans={}
            for row in source['outbox']:
                outer=json.loads(row['payload_json']); raw=outer['payload']; env=json.loads(raw); plan=env['intent']
                if hashlib.sha256(raw.encode()).hexdigest()!=outer['sha256'] or env['schema']!='CAMPAIGN_INTENT_V1':raise ValueError('plan digest')
                if plan.get('campaign_id')!=campaign_id:continue
                cid=plan['client_order_id']
                if cid in plans or any(plan.get(k)!=row[k] for k in ('intent_id','purpose','client_order_id')) or plan['symbol']!=symbol or plan['side']!=side:raise ValueError('plan identity')
                plans[cid]=plan
            retired={r['client_id']:r for r in source['retired_entry_orders']}
            entries={r['client_id']:r for r in source['entry_financial_state']}
            exits={r['client_id']:r for r in source['exit_financial_state']}
            if not plans or set(plans)!=set(retired) or set(entries)-set(plans) or set(exits)&set(plans):raise ValueError('plan coverage')
            seen=set()
            for cid,r in retired.items():
                receipt=json.loads(r['receipt_json']); qty=F(receipt['executedQty'])
                if r['account_id']!=aid or r['symbol']!=symbol or r['side']!=side or receipt['symbol']!=symbol or receipt['side']!=side or receipt['clientOrderId']!=cid:raise ValueError('retired owner')
                if receipt['status'] not in {'FILLED','CANCELED','EXPIRED','EXPIRED_IN_MATCH','REJECTED'}:raise ValueError('nonterminal entry')
                if qty==0:
                    if receipt['status']=='FILLED' or cid in entries or any(t['client_id']==cid for t in source['entry_financial_trades']):raise ValueError('zero receipt conflict')
                    page_ids.append({'role':'ENTRY_ZERO','client_id':cid,'receipt':receipt});continue
                if cid not in entries or json.loads(entries[cid]['receipt_json'])!=receipt:raise ValueError('entry receipt mismatch')
            for role,rows,expected_side in (('ENTRY',entries,side),('EXIT',exits,opposite)):
                for cid,r in sorted(rows.items()):
                    receipt=json.loads(r['receipt_json']); proof=json.loads(r['proof_json']); oid=receipt.get('actualOrderId') or receipt['orderId']
                    if r['reason'] or r['account_id']!=aid or (role=='EXIT' and not r['applied']):raise ValueError('uncertified page')
                    if any(receipt.get(k)!=v for k,v in {'symbol':symbol,'side':expected_side,'clientOrderId':cid}.items()):raise ValueError('page owner')
                    if role=='EXIT' and not any(o['client_order_id']==cid and o['symbol']==symbol and o['side']==opposite and o['purpose'] in {'PROTECTION','CAMPAIGN_TRAIL','CAMPAIGN_EXIT'} and str(o['order_id'] or receipt['orderId'])==receipt['orderId'] for o in source['campaign_orders']):raise ValueError('exit owner')
                    stored=[t for t in source['entry_financial_trades'] if t['client_id']==cid]
                    if any(t['account_id']!=aid or t['symbol']!=symbol or t['order_id']!=oid for t in stored):raise ValueError('trade owner')
                    raw=[json.loads(t['payload_json']) for t in stored]
                    accepted,reason,totals=evaluate_trade_page(symbol,expected_side,oid,receipt['executedQty'],raw,[])
                    if reason or proof!={'schema':role+'_TRADE_PAGE_V1','account_id':aid,'receipt':receipt,'totals':totals,'trades':accepted}:raise ValueError('page digest mismatch')
                    page_ids.append({'role':role,'client_id':cid,'receipt':receipt,'trade_ids':totals['trade_ids']})
                    for t in accepted:
                        if t['id'] in seen:raise ValueError('duplicate trade')
                        seen.add(t['id']); q=F(t['qty']); sequence.append((int(t['time']),role,t['id'],q))
                        fees[t['commissionAsset']]+=F(t['commission']);pnl+=F(t['realizedPnl'])
                        if role=='ENTRY':entry+=q
                        else:closed+=q
            if len(seen)!=len(source['entry_financial_trades']) or entry<=0 or entry!=closed:raise ValueError('quantity coverage')
            # Time ties with opposite roles require a proven sequence; do not
            # invent a chronological ordering from lexicographic IDs.
            by_time=defaultdict(set)
            for stamp,role,_,_ in sequence:by_time[stamp].add(role)
            if any(len(x)>1 for x in by_time.values()):raise ValueError('ambiguous sequence')
            remaining=F(0)
            for _,role,_,q in sorted(sequence):
                remaining+=q if role=='ENTRY' else -q
                if remaining<0:raise ValueError('exit before entry')
        except (ValueError,TypeError,ArithmeticError,KeyError,AttributeError,RuntimeError) as exc:
            errors.append(str(exc))
        cert={'schema':'R99_CLOSURE_WITNESS_V1','campaign_id':campaign_id,'campaign_revision':owner['state_revision'],'source_sha256':digest,
              'flat_observation':{k:flat_observation.get(k) for k in ('symbol','positionSide','positionAmt')},
              'quantity_closed':not errors,'entry_quantity':str(entry),'exit_quantity':str(closed),
              'fees_by_asset':{k:str(v) for k,v in sorted(fees.items())},'realized_pnl_before_fees':str(pnl),'pages':page_ids,
              'sequence':[[ms,role,tid,str(q)] for ms,role,tid,q in sorted(sequence)],'funding_status':'UNVERIFIED',
              'release_authorized':False,'blockers':errors+['CAMPAIGN_FUNDING_COMPLETENESS_UNPROVEN','RELEASE_POLICY_NOT_APPROVED']}
        cert['witness_sha256']=hashlib.sha256(json.dumps(cert,sort_keys=True,separators=(',',':'),allow_nan=False).encode()).hexdigest()
        text=json.dumps(cert,sort_keys=True)
        if not self.conn.execute("SELECT 1 FROM campaign_events WHERE campaign_id=? AND event='R99_CLOSURE_WITNESS' AND payload_json=?",(campaign_id,text)).fetchone():
            self.log_campaign_event(campaign_id,'R99_CLOSURE_WITNESS',reason='HISTORICAL_ONLY' if not errors else 'UNPROVEN',payload=cert)
        return cert

    def r99_closure_witness_status(self,campaign_id):
        """A historical witness cannot silently authorize a later state."""
        import hashlib
        _,digest=self._r99_closure_source(campaign_id)
        row=self.conn.execute("SELECT payload_json FROM campaign_events WHERE campaign_id=? AND event='R99_CLOSURE_WITNESS' ORDER BY id DESC LIMIT 1",(campaign_id,)).fetchone()
        if not row:return 'MISSING'
        try:
            cert=json.loads(row[0]); checksum=cert.pop('witness_sha256')
            if checksum!=hashlib.sha256(json.dumps(cert,sort_keys=True,separators=(',',':'),allow_nan=False).encode()).hexdigest():return 'UNPROVEN'
            if cert['campaign_id']!=campaign_id or cert['schema']!='R99_CLOSURE_WITNESS_V1' or cert['release_authorized'] is not False:return 'UNPROVEN'
            if cert['source_sha256']!=digest:return 'STALE_OR_CONTRADICTORY'
            return 'CURRENT_HISTORICAL_WITNESS' if cert['quantity_closed'] is True else 'UNPROVEN'
        except (ValueError,TypeError,KeyError,AttributeError):return 'UNPROVEN'

    def _r100_certificate_source(self,campaign_id):
        """Versioned account and order evidence for the existing closure journal.

        Keep the R99 digest contract separate so old witnesses remain readable.
        Account history can invalidate a certificate but does not establish that
        an income amount belongs to one named entry tranche.
        """
        import hashlib
        source,r99_digest=self._r99_closure_source(campaign_id)
        account_ids={r['account_id'] for t in ('entry_financial_state','exit_financial_state','retired_entry_orders') for r in source[t]}
        source['account_wallet_reconciliation_events']=sorted((dict(r) for aid in sorted(account_ids) for r in self.conn.execute('SELECT * FROM account_wallet_reconciliation_events WHERE account_id=?',(aid,))),key=lambda r:json.dumps(r,sort_keys=True))
        # Other owners of the same symbol matter even if a local campaign is closed.
        # A local timestamp is not an authoritative exchange exposure interval.
        source['other_symbol_owners']=[dict(r) for r in self.conn.execute('SELECT campaign_id,state,state_revision FROM campaigns WHERE symbol=? AND campaign_id!=? ORDER BY campaign_id',(source['owner']['symbol'],campaign_id))]
        digest=hashlib.sha256(json.dumps(source,sort_keys=True,separators=(',',':'),allow_nan=False).encode()).hexdigest()
        return source,r99_digest,digest

    def record_r100_reconciliation_certificate(self,campaign_id,flat_observation,observed_at_ms):
        """Extend the existing closure witness, not a financial-release authority.

        The caller must supply a fresh signed flat observation from the existing
        runtime. The local observed timestamp is not an exchange execution time.
        Known signed fill arithmetic and economic-time income candidates are
        separated from account completeness and owner-approved release.
        """
        import hashlib
        from fractions import Fraction as F
        from collections import defaultdict
        if not self._transaction_active:raise RuntimeError('RECONCILIATION_CERTIFICATE_TRANSACTION_REQUIRED')
        if type(observed_at_ms) is not int or observed_at_ms<=0:raise ValueError('observation time')
        witness=self.record_r99_closure_witness(campaign_id,flat_observation)
        source,r99_digest,digest=self._r100_certificate_source(campaign_id)
        owner=source['owner']; symbol=owner['symbol']
        blockers=list(witness['blockers']); fill_rows=[]; income=[]; covered=False; candidate=defaultdict(F)
        quantities={'ENTRY':F(0),'EXIT':F(0)}; notional={'ENTRY':F(0),'EXIT':F(0)}
        if witness['quantity_closed'] and witness['source_sha256']==r99_digest:
            roles={p['client_id']:p['role'] for p in witness['pages']}
            plans={}
            for row in source['outbox']:
                plan=json.loads(json.loads(row['payload_json'])['payload'])['intent']
                if plan.get('campaign_id')==campaign_id:plans[plan['client_order_id']]=plan
            for row in source['entry_financial_trades']:
                t=json.loads(row['payload_json']);cid=row['client_id'];role=roles[cid]
                q=F(t['qty']);price=F(t['price']);quantities[role]+=q;notional[role]+=q*price
                # Entry order grouping is proven; exit-to-entry tranche identity is not.
                fill_rows.append({'role':role,'client_id':cid,'order_id':t['orderId'],'trade_id':t['id'],
                    'economic_ms':int(t['time']),'quantity':str(q),'price':str(price),
                    'commission':t['commission'],'commission_asset':t['commissionAsset'],'realized_pnl':t['realizedPnl'],
                    'entry_intent_id':plans[cid]['intent_id'] if role=='ENTRY' else None,
                    'signal_id':plans[cid]['signal_id'] if role=='ENTRY' else None,
                    'exit_tranche_attribution':'UNPROVEN' if role=='EXIT' else 'NOT_APPLICABLE'})
            fill_rows.sort(key=lambda t:(t['economic_ms'],t['trade_id']))
            stamps={t['economic_ms'] for t in fill_rows};first=min(stamps);last=max(stamps)
            # Coverage is inclusive and must be gap-free. Even a recorded clean
            # income window is not a permanent guarantee against late events.
            end=first-1
            for w in sorted(source['account_income_windows'],key=lambda x:(x['start_ms'],x['end_ms'])):
                if w['reason'] or w['end_ms']<first or w['start_ms']>last:continue
                if w['start_ms']<=end+1:end=max(end,w['end_ms'])
            covered=end>=last
            if not covered:blockers.append('CAMPAIGN_INCOME_WINDOW_COVERAGE_UNPROVEN')
            if any(w['reason'] and w['start_ms']<=last and w['end_ms']>=first for w in source['account_income_windows']) or any(w['start_ms']<=last and w['end_ms']>=first for w in source['account_income_anomalies']):
                blockers.append('CAMPAIGN_INCOME_WINDOW_CONFLICT')
            if source['other_symbol_owners']:blockers.append('OTHER_SYMBOL_CAMPAIGN_EXPOSURE_UNPROVEN')
            for row in source['account_income_postings']:
                t=json.loads(row['payload_json'])
                if t['incomeType']!='FUNDING_FEE' or t['symbol'] not in (symbol,''):continue
                stamp=int(t['time']);q=None
                if t['symbol']=='':kind='SYMBOL_UNATTRIBUTED'
                elif stamp in stamps:kind='EXECUTION_TIME_TIE_UNRESOLVED'
                else:
                    q=sum((F(x['quantity'])*(1 if x['role']=='ENTRY' else -1) for x in fill_rows if x['economic_ms']<stamp),F(0))
                    kind='OPEN_POSITION_CANDIDATE' if q>0 else 'OUTSIDE_PROVEN_POSITION'
                    if q>0:candidate[t['asset']]+=F(t['income'])
                income.append({'transaction_id':t['tranId'],'economic_ms':stamp,'symbol':t['symbol'],'asset':t['asset'],
                    'amount':t['income'],'position_qty_before':None if q is None else str(q),'classification':kind,
                    'campaign_attribution':'UNPROVEN','observation_ms':None})
            if any(i['classification'] in ('EXECUTION_TIME_TIE_UNRESOLVED','SYMBOL_UNATTRIBUTED') for i in income):blockers.append('FUNDING_ATTRIBUTION_AMBIGUOUS')
        else:blockers.append('SIGNED_FILL_ARITHMETIC_UNPROVEN')
        cert={'schema':'R100_RECONCILIATION_CERTIFICATE_V1','campaign_id':campaign_id,'symbol':symbol,'side':owner['side'],
            'financial_revision':owner['state_revision'],'source_sha256':digest,'closure_witness_sha256':witness['witness_sha256'],
            'observation_ms_local':observed_at_ms,'flat_observation':witness['flat_observation'],
            'exposure_closed':witness['quantity_closed'],'signed_fill_arithmetic':'PROVEN' if witness['quantity_closed'] else 'UNPROVEN',
            'campaign_financial_finalization':'UNVERIFIED','financial_event_completeness':'UNVERIFIED','release_authorized':False,
            'quantity_by_role':{k:str(v) for k,v in quantities.items()},'notional_by_role':{k:str(v) for k,v in notional.items()},
            'average_price_by_role':{k:str(notional[k]/v) if v else None for k,v in quantities.items()},
            'fees_by_asset':witness['fees_by_asset'],'realized_pnl_before_fees':witness['realized_pnl_before_fees'],
            'signed_fills':fill_rows,'order_pages':witness['pages'],'funding_observed_window_covered':covered,
            'funding_candidates':sorted(income,key=lambda t:(t['economic_ms'],t['transaction_id'])),
            'funding_candidate_sum_by_asset':{k:str(v) for k,v in sorted(candidate.items())},
            'funding_final_attribution':'UNPROVEN','blockers':sorted(set(blockers))}
        # Do not let a local persistence timestamp impersonate an exchange clock.
        # The existing campaign_events row has its own SQLite creation timestamp.
        cert['certificate_sha256']=hashlib.sha256(json.dumps(cert,sort_keys=True,separators=(',',':'),allow_nan=False).encode()).hexdigest()
        text=json.dumps(cert,sort_keys=True)
        if not self.conn.execute("SELECT 1 FROM campaign_events WHERE campaign_id=? AND event='R100_RECONCILIATION_CERTIFICATE' AND payload_json=?",(campaign_id,text)).fetchone():
            self.log_campaign_event(campaign_id,'R100_RECONCILIATION_CERTIFICATE',reason='HISTORICAL_ONLY_NO_RELEASE',payload=cert)
        return cert

    def r100_reconciliation_certificate_status(self,campaign_id):
        import hashlib
        _,_,digest=self._r100_certificate_source(campaign_id)
        row=self.conn.execute("SELECT payload_json FROM campaign_events WHERE campaign_id=? AND event='R100_RECONCILIATION_CERTIFICATE' ORDER BY id DESC LIMIT 1",(campaign_id,)).fetchone()
        if not row:return 'MISSING'
        try:
            cert=json.loads(row[0]);checksum=cert.pop('certificate_sha256')
            if checksum!=hashlib.sha256(json.dumps(cert,sort_keys=True,separators=(',',':'),allow_nan=False).encode()).hexdigest():return 'UNPROVEN'
            if cert['campaign_id']!=campaign_id or cert['schema']!='R100_RECONCILIATION_CERTIFICATE_V1' or cert['release_authorized'] is not False:return 'UNPROVEN'
            if cert['source_sha256']!=digest:return 'STALE_OR_CONTRADICTORY'
            if self.r99_closure_witness_status(campaign_id)!='CURRENT_HISTORICAL_WITNESS':return 'UNPROVEN'
            witness_row=self.conn.execute("SELECT payload_json FROM campaign_events WHERE campaign_id=? AND event='R99_CLOSURE_WITNESS' ORDER BY id DESC LIMIT 1",(campaign_id,)).fetchone()
            if cert['closure_witness_sha256']!=json.loads(witness_row[0])['witness_sha256']:return 'STALE_OR_CONTRADICTORY'
            return 'CURRENT_HISTORICAL_CERTIFICATE_NO_RELEASE' if cert['exposure_closed'] is True else 'UNPROVEN'
        except (ValueError,TypeError,KeyError,AttributeError):return 'UNPROVEN'

    def _require_resolved_risk_ledger(self, equity=None, portfolio_limit=None):
        """Called under BEGIN IMMEDIATE; uncertainty is not available risk."""
        if not self._transaction_active:
            raise RuntimeError("QUOTE_RISK_LEDGER_TRANSACTION_REQUIRED")
        if self.state_get('r96_incremental_research') is not None:
            from fractions import Fraction
            view=self.r97_retained_commitment_view()
            if equity is not None and portfolio_limit is not None and view['retained']>Fraction(equity)*Fraction(portfolio_limit):
                raise RuntimeError('R97_EXACT_PORTFOLIO_CAP')
            # Even a complete retained-entry view does not prove exit allocation,
            # cross-store recovery, account equity freshness or owner approval.
            raise RuntimeError('R96_EXACT_LEDGER_RESEARCH_NO_NEW_RISK')
        if self.conn.execute("SELECT 1 FROM bot_state WHERE key GLOB 'entry_fill_audit:*' "
                             "OR key GLOB 'entry_fill_conflict:*' OR key GLOB 'exit_client_order_id:*' "
                             "OR key GLOB 'exit_financial_conflict:*' LIMIT 1").fetchone():
            raise RuntimeError("QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED")
        if self.conn.execute("SELECT 1 FROM retired_financial_rechecks WHERE reason!='' LIMIT 1").fetchone():
            raise RuntimeError("QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED")
        if self.state_get("financial_account_binding_conflict") is not None:
            raise RuntimeError("QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED")
        if self.conn.execute("SELECT 1 FROM account_income_windows WHERE reason!='' LIMIT 1").fetchone():
            raise RuntimeError("QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED")
        if self.conn.execute("SELECT 1 FROM account_wallet_reconciliation WHERE reason!='' LIMIT 1").fetchone():
            raise RuntimeError("QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED")
        if self.conn.execute("SELECT 1 FROM exit_financial_state WHERE applied=0 OR reason!='' LIMIT 1").fetchone():
            raise RuntimeError("QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED")
        if self.conn.execute("SELECT 1 FROM bot_state WHERE key LIKE 'position_state:%' "
                             "AND UPPER(value)='RECONCILE_REQUIRED' LIMIT 1").fetchone():
            raise RuntimeError("QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED")
        if self.conn.execute("SELECT 1 FROM campaigns WHERE state NOT IN ('CLOSED','FLAT') "
                             "AND (state='RECONCILE_REQUIRED' OR reconciliation_state IS NULL "
                             "OR reconciliation_state!='CLEAN') LIMIT 1").fetchone():
            raise RuntimeError("QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED")

    def _quote_risk_rows_exact(self):
        """Decimal view of represented SQLite REAL amounts, not exchange precision."""
        rows = self.open_campaigns()
        for row in rows:
            try:
                opened = self._bounded_quote_decimal(row['open_risk_quote'])
                pending = self._bounded_quote_decimal(row['pending_risk_quote'])
            except (ArithmeticError, ValueError, TypeError) as exc:
                raise RuntimeError("PORTFOLIO_RISK_LEDGER_UNPROVEN") from exc
            yield row, opened, pending

    def _require_current_dispatch_evidence(self, intent, expected_revision):
        """Called in the same writer snapshot as the final quote-risk fence.

        A conflict cannot prove that *another* writer never sent the order.
        Consequently the caller must reconcile, not retire the reservation.
        This is not a distributed transaction with the exchange.
        """
        import hashlib
        from dataclasses import asdict
        if not self._transaction_active:
            raise DispatchEvidenceConflict('DISPATCH_EVIDENCE_CHANGED:TRANSACTION_REQUIRED')
        try:
            row=self.conn.execute('SELECT * FROM execution_intents WHERE intent_id=?',(intent.intent_id,)).fetchone()
            if row is None or row['status']!='DISPATCHING':raise ValueError('STATUS')
            if any(row[k]!=getattr(intent,k) for k in ('symbol','side','order_type','purpose','client_order_id','hypothesis_id')):raise ValueError('IDENTITY')
            if row['required_context_versions_json']!=json.dumps(dict(intent.required_context_versions),sort_keys=True) or row['invalidation_level']!=float(intent.invalidation_level or 0):raise ValueError('CONTEXT')
            events=self.conn.execute("SELECT payload_json FROM execution_events WHERE intent_id=? AND event='OUTBOX_PREPARED'",(intent.intent_id,)).fetchall()
            if len(events)!=1:raise ValueError('OUTBOX_COUNT')
            outer=json.loads(events[0][0]);raw=outer['payload'];digest=hashlib.sha256(raw.encode()).hexdigest()
            if digest!=outer['sha256']:raise ValueError('OUTBOX_DIGEST')
            env=json.loads(raw)
            if env.get('schema')!='CAMPAIGN_INTENT_V1' or env['intent']!=json.loads(json.dumps(asdict(intent),allow_nan=False)):raise ValueError('PLAN')
            owner=self.get_campaign(intent.campaign_id)
            if owner is None or owner['state_revision']!=expected_revision or owner['symbol']!=intent.symbol or owner['side']!=intent.side or owner['state']!=('ENTRY_PENDING' if intent.purpose=='CAMPAIGN_ENTRY' else 'ADD_ON_PENDING'):raise ValueError('OWNER_REVISION_OR_STATE')
            tags=json.loads(owner['tags_json'] or '{}')
            if tags.get('pending_order_client_id')!=intent.client_order_id or self.state_get('entry_client_order_id:'+intent.symbol)!=intent.client_order_id:raise ValueError('OWNER_POINTER')
            if Decimal(str(env['trigger_price']))!=Decimal(str(tags['pending_order_trigger'])) or Decimal(str(intent.quantity))!=Decimal(str(tags['pending_order_quantity'])) or Decimal(str(intent.capital_reserved_quote))!=Decimal(str(owner['capital_reserved_quote'])):raise ValueError('OWNER_PLAN')
            return digest
        except (ValueError,TypeError,KeyError,AttributeError,ArithmeticError) as exc:
            raise DispatchEvidenceConflict('DISPATCH_EVIDENCE_CHANGED:'+str(exc)) from exc

    def require_campaign_quote_risk(self, *, campaign_id, reservation_id, expected_pending_quote,
                                    equity_quote, portfolio_limit_pct, campaign_limit_pct,
                                    entry_limit_pct, intent_id=None, dispatch_intent=None, expected_revision=None):
        """Revalidate committed USDT liabilities against ONE signed equity basis.

        The caller supplies a short-lived authenticated observation. This
        transaction does not perform exchange I/O or release a reservation.
        It includes the proposed reservation exactly once, even on a retry.
        """
        def number(value, *, positive=False):
            try:
                return self._bounded_quote_decimal(value, positive=positive)
            except Exception as exc:
                raise RuntimeError("QUOTE_RISK_LEDGER_UNPROVEN") from exc
        equity = number(equity_quote, positive=True)
        portfolio_limit = number(portfolio_limit_pct, positive=True)
        campaign_limit = number(campaign_limit_pct, positive=True)
        entry_limit = number(entry_limit_pct, positive=True)
        if portfolio_limit > Decimal("0.006") or campaign_limit > Decimal("0.006") or entry_limit > Decimal("0.0025"):
            raise RuntimeError("QUOTE_RISK_LEDGER_LIMIT_UNPROVEN")
        expected = number(expected_pending_quote, positive=True)
        with self.transaction(), localcontext() as ctx:
            ctx.prec = 1000  # exact sum/product of finite binary64 representations
            dispatch_digest=None
            if dispatch_intent is not None:
                if (dispatch_intent.intent_id!=intent_id or dispatch_intent.campaign_id!=campaign_id or
                    dispatch_intent.client_order_id!=reservation_id):
                    raise DispatchEvidenceConflict('DISPATCH_EVIDENCE_CHANGED:FENCE_ARGUMENTS')
                dispatch_digest=self._require_current_dispatch_evidence(dispatch_intent,expected_revision)
                if any(str(self.state_get(flag,'false')).strip().lower() not in {'false','0',''} for flag in ('kill_switch_latched','entry_admission_paused')):
                    raise RuntimeError('QUOTE_RISK_LEDGER_ADMISSION_REVOKED')
            self._require_resolved_risk_ledger(equity,portfolio_limit)
            total = Decimal(0)
            target = None
            for row, opened, pending in self._quote_risk_rows_exact():
                total += opened + pending
                if row["campaign_id"] == campaign_id:
                    tags = json.loads(row["tags_json"] or "{}")
                    if not reservation_id or tags.get("pending_order_client_id") != reservation_id or pending != expected:
                        raise RuntimeError("QUOTE_RISK_LEDGER_RESERVATION_CHANGED")
                    target = opened + pending
            if target is None:
                raise RuntimeError("QUOTE_RISK_LEDGER_OWNER_MISSING")
            # R81: a storage tolerance is not authority for new exposure.
            if expected > equity * entry_limit:
                raise RuntimeError("QUOTE_RISK_LEDGER_ENTRY_CAP")
            if target > equity * campaign_limit:
                raise RuntimeError("QUOTE_RISK_LEDGER_CAMPAIGN_CAP")
            if total > equity * portfolio_limit:
                raise RuntimeError("QUOTE_RISK_LEDGER_PORTFOLIO_CAP")
            proof = {"schema": "QUOTE_RISK_FENCE_V1", "reservation_id": reservation_id,
                     "campaign_id": campaign_id, "equity_usdt": str(equity),
                     "pending_usdt": str(expected), "campaign_usdt": str(target),
                     "portfolio_usdt": str(total), "portfolio_cap_usdt": str(equity * portfolio_limit)}
            if dispatch_digest is not None:
                proof.update({'dispatch_outbox_sha256':dispatch_digest,'dispatch_campaign_revision':expected_revision,'dispatch_status':'DISPATCHING'})
            if intent_id is not None:
                self.save_execution_event(intent_id, "QUOTE_RISK_REVALIDATED", proof)
            return proof

    @_db_locked
    def reserve_campaign_risk(self, campaign, *, equity_quote, portfolio_limit_pct):
        """Reserve new exposure without replacing an unresolved prior liability."""
        data = campaign.to_dict() if hasattr(campaign, "to_dict") else dict(campaign)
        try:
            equity_exact = self._bounded_quote_decimal(equity_quote, positive=True)
            limit_exact = self._bounded_quote_decimal(portfolio_limit_pct, positive=True)
            if limit_exact > Decimal("0.006"):
                raise ValueError("portfolio limit exceeds configured ceiling")
            equity, limit = float(equity_exact), float(limit_exact)
            if not (math.isfinite(equity) and equity > 0 and math.isfinite(limit) and limit > 0):
                raise ValueError("unrepresentable quote amount")
        except (ArithmeticError, ValueError, TypeError) as exc:
            raise RuntimeError("PORTFOLIO_RISK_RESERVATION_INPUTS_UNPROVEN") from exc
        tags = data.get("tags") or {}
        reservation_id = str(tags.get("pending_order_client_id") or tags.get("pending_order_id") or "")
        if not reservation_id:
            raise RuntimeError("PORTFOLIO_RISK_RESERVATION_IDENTITY_UNPROVEN")
        campaign_id = str(data.get("campaign_id") or "")
        if not campaign_id:
            raise RuntimeError("PORTFOLIO_RISK_RESERVATION_CAMPAIGN_ID_MISSING")
        state = str(data.get("state") or "")
        try:
            new_open = float(data["open_risk_quote"])
            new_pending = float(data["pending_risk_quote"])
        except (KeyError, TypeError, ValueError, OverflowError) as exc:
            raise RuntimeError("PORTFOLIO_RISK_RESERVATION_AMOUNT_INVALID") from exc
        new_risk = new_open + new_pending
        if not (math.isfinite(new_open) and new_open >= 0 and math.isfinite(new_pending)
                and new_pending > 0 and math.isfinite(new_risk)):
            raise RuntimeError("PORTFOLIO_RISK_RESERVATION_AMOUNT_INVALID")
        if state in {"CLOSED", "FLAT"}:
            raise RuntimeError("PORTFOLIO_RISK_RESERVATION_TERMINAL_CAMPAIGN")
        cap = equity * limit
        tolerance = max(1e-8, cap * 1e-9)  # legacy receipt comparison ONLY
        with self.transaction(), localcontext() as ctx:
            ctx.prec = 1000
            previous = self.conn.execute(
                "SELECT * FROM campaigns WHERE campaign_id=?", (campaign_id,),
            ).fetchone()
            expected_revision = data.get("state_revision", 0)
            actual_revision = int(previous["state_revision"]) if previous is not None else 0
            if type(expected_revision) is not int or expected_revision != actual_revision:
                raise RuntimeError("CAMPAIGN_STATE_REVISION_CONFLICT")
            previous_tags = json.loads(previous["tags_json"] or "{}") if previous is not None else {}
            old_open = 0.0
            old_pending = 0.0
            if previous is not None:
                if previous["state"] in {"CLOSED", "FLAT"}:
                    raise RuntimeError("PORTFOLIO_RISK_RESERVATION_TERMINAL_CAMPAIGN")
                if previous["symbol"] != data.get("symbol") or previous["side"] != data.get("side"):
                    raise RuntimeError("PORTFOLIO_RISK_RESERVATION_CAMPAIGN_IDENTITY_CHANGED")
                if previous["open_risk_quote"] is None or previous["pending_risk_quote"] is None:
                    raise RuntimeError("PORTFOLIO_RISK_RESERVATION_AMOUNT_INVALID")
                old_open, old_pending = float(previous["open_risk_quote"]), float(previous["pending_risk_quote"])
                if not all(math.isfinite(x) and x >= 0 for x in (old_open, old_pending)):
                    raise RuntimeError("PORTFOLIO_RISK_RESERVATION_AMOUNT_INVALID")
            # A retry receipt is not authority to bypass a newly latched
            # research reconciliation fence or an increased exact obligation.
            if self.state_get('r96_incremental_research') is not None:
                self._require_resolved_risk_ledger(equity_exact,limit_exact)
            prior_event = self.conn.execute(
                "SELECT payload_json FROM campaign_events "
                "WHERE campaign_id=? AND event='RESERVE' AND order_id=? LIMIT 1",
                (campaign_id, reservation_id),
            ).fetchone()
            if prior_event is not None:
                # A retry cannot write an older snapshot, revive a released
                # reservation, or reduce a confirmed partial-fill obligation.
                try:
                    prior_payload = json.loads(prior_event["payload_json"] or "{}")
                    prior_risk = float(prior_payload["campaign_risk_after_quote"])
                except Exception as exc:
                    raise RuntimeError("PORTFOLIO_RISK_RESERVATION_LEDGER_CORRUPT") from exc
                if (previous is None or old_pending <= 0
                        or previous_tags.get("pending_order_client_id") != reservation_id
                        or old_open != new_open or old_pending != new_pending
                        or not math.isfinite(prior_risk) or abs(prior_risk - new_risk) > tolerance):
                    raise RuntimeError("PORTFOLIO_RISK_RESERVATION_IDEMPOTENCY_CONFLICT")
                # A durable receipt identifies an existing reservation, not
                # permission to dispatch against a newer equity/recovery state.
                # Revalidate under this same writer lock, without adding risk.
                self._require_resolved_risk_ledger(equity_exact,limit_exact)
                current_total=sum((a+b for _,a,b in self._quote_risk_rows_exact()),Decimal(0))
                if current_total>equity_exact*limit_exact:
                    raise RuntimeError("PORTFOLIO_RISK_RESERVATION_EXCEEDED:RETRY_CURRENT_CAP")
                return prior_payload
            # A different order ID must never implicitly replace an order whose
            # exchange terminal outcome has not yet been consumed by recovery.
            if previous is not None and (old_pending > 0 or previous["state"] in {
                    "ENTRY_ARMING", "ENTRY_PENDING", "ADD_ON_ARMING", "ADD_ON_PENDING",
                    "RECONCILE_REQUIRED"}):
                raise RuntimeError("PORTFOLIO_RISK_PRIOR_RESERVATION_UNRESOLVED")
            if previous is not None and old_open != new_open:
                raise RuntimeError("PORTFOLIO_RISK_OPEN_EXPOSURE_CHANGED")
            self._require_resolved_risk_ledger()
            # This check shares the writer lock with the commitment. A new
            # campaign cannot race an already-owned symbol in another process.
            rows = list(self._quote_risk_rows_exact())
            if any(row['campaign_id'] != campaign_id and row['symbol'] == data.get('symbol')
                   for row, _, _ in rows):
                raise RuntimeError("PORTFOLIO_RISK_SYMBOL_ALREADY_OWNED")
            used_exact = sum((a+b for _, a, b in rows), Decimal(0))
            old_exact = Decimal(str(old_open)) + Decimal(str(old_pending))
            new_exact = Decimal(str(new_open)) + Decimal(str(new_pending))
            after_exact = used_exact - old_exact + new_exact
            cap_exact = equity_exact * limit_exact
            if after_exact < 0 or not after_exact.is_finite():
                raise RuntimeError("PORTFOLIO_RISK_LEDGER_UNPROVEN")
            if after_exact > cap_exact:
                raise RuntimeError(
                    "PORTFOLIO_RISK_RESERVATION_EXCEEDED:"
                    f"used={used_exact};old={old_exact};new={new_exact};"
                    f"after={after_exact};cap={cap_exact}"
                )
            used_before, old_risk, reserved_after = map(float, (used_exact, old_exact, after_exact))
            payload = {
                "schema": "WILLIAMS_PORTFOLIO_RISK_RESERVATION_V2",
                "reservation_id": reservation_id,
                "symbol": str(data.get("symbol") or ""),
                "equity_quote": equity,
                "portfolio_limit_pct": limit,
                "portfolio_limit_quote": cap,
                "reserved_before_quote": used_before,
                "reserved_after_quote": reserved_after,
                "campaign_risk_before_quote": old_risk,
                "campaign_risk_after_quote": new_risk,
                "risk_delta_quote": new_risk - old_risk,
                "strict_quote_evidence": {"reserved_before": str(used_exact),
                    "reserved_after": str(after_exact), "cap": str(cap_exact)},
                "campaign_revision_before": actual_revision,
                "campaign_revision_after": actual_revision + 1,
                "signal_id": str(
                    ((tags.get("pending_signal") or {}).get("signal") or {}).get("signal_id")
                    or data.get("current_signal_id") or data.get("origin_signal_id") or ""
                ),
            }
            self.save_campaign(campaign)
            self.log_campaign_event(
                campaign_id, "RESERVE", order_id=reservation_id,
                reason="ATOMIC_BEGIN_IMMEDIATE_PORTFOLIO_RISK_RESERVATION",
                payload=payload,
            )
        return payload

    @_db_locked
    def campaign_capital_reserved_quote(self):
        row=self.conn.execute(
            "SELECT COALESCE(SUM(capital_reserved_quote),0) AS capital "
            "FROM campaigns WHERE state NOT IN ('CLOSED','FLAT')"
        ).fetchone()
        return float(row["capital"] or 0.0)

    @_db_locked
    def recent_orders(self, symbol, limit=100):
        return [
            dict(r)
            for r in self.conn.execute(
                'SELECT * FROM orders WHERE symbol=? '
                'ORDER BY id DESC LIMIT ?',
                (str(symbol).upper(), int(limit))
            ).fetchall()
        ]

    @_db_locked
    def recent_all_orders(self, limit=200):
        return [
            dict(r)
            for r in self.conn.execute(
                'SELECT * FROM orders ORDER BY id DESC LIMIT ?',
                (max(1, min(int(limit), 1000)),)
            ).fetchall()
        ]

    @_db_locked
    def trades_today(self, symbol):
        return int(
            self.conn.execute(
                "SELECT COUNT(*) FROM trades "
                "WHERE symbol=? AND entry_time >= date('now')",
                (str(symbol).upper(),)
            ).fetchone()[0]
        )

    @_db_locked
    def pnl_today(self, symbol):
        r = self.conn.execute(
            "SELECT COALESCE(SUM(pnl),0) AS pnl FROM trades "
            "WHERE symbol=? AND exit_time IS NOT NULL "
            "AND exit_time >= date('now')",
            (str(symbol).upper(),)
        ).fetchone()
        return float(r['pnl'] or 0)

    @_db_locked
    def pnl_today_all(self):
        """Net realized PnL across the portfolio, including recorded commissions."""
        row = self.conn.execute(
            "SELECT COALESCE(SUM(COALESCE(pnl,0) - ABS(COALESCE(fees,0))),0) AS pnl "
            "FROM trades WHERE exit_time IS NOT NULL AND exit_time >= date('now')"
        ).fetchone()
        return float(row['pnl'])

    @_db_locked
    def consecutive_losses(self, symbol, limit=20):
        rows = self.conn.execute(
            'SELECT pnl FROM trades WHERE symbol=? '
            'AND exit_time IS NOT NULL ORDER BY id DESC LIMIT ?',
            (str(symbol).upper(), int(limit))
        ).fetchall()
        n = 0
        for r in rows:
            if float(r['pnl'] or 0) < 0:
                n += 1
            else:
                break
        return n

    @_db_locked
    def last_exit_time(self, symbol):
        r = self.conn.execute(
            'SELECT exit_time FROM trades '
            'WHERE symbol=? AND exit_time IS NOT NULL '
            'ORDER BY id DESC LIMIT 1',
            (str(symbol).upper(),)
        ).fetchone()
        return r['exit_time'] if r else None

"""C-AG0 two runnable workflow candidates; synthetic local REST only."""
import argparse
import json
import operator
import os
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from contextlib import contextmanager
from typing import Annotated, Literal, TypedDict

import psycopg
import psutil
from psycopg.conninfo import conninfo_to_dict
from pydantic import BaseModel, ConfigDict, Field, model_validator

from mock_java import Rest


class Route(BaseModel):
    model_config = ConfigDict(extra="forbid")
    route: Literal["single", "cross"]


class Candidate(BaseModel):
    model_config = ConfigDict(extra="forbid")
    actionType: Literal["OUTBOX_REPLAY"]
    eventType: Literal["seckill.entitlement.requested"]
    eventId: Literal["synthetic-event"]


class Plan(BaseModel):
    model_config = ConfigDict(extra="forbid")
    route: Literal["single", "cross"]
    domains: list[Literal["AG-BIZ", "AG-ORDER", "AG-MQ", "AG-SYS"]] = Field(min_length=1, max_length=3)
    replans: int = Field(ge=0, le=1)
    tool_budget: int = Field(ge=1, le=30)

    @model_validator(mode="after")
    def cardinality(self):
        if len(set(self.domains)) != len(self.domains):
            raise ValueError("duplicate domains")
        if self.route == "single" and (len(self.domains) != 1 or self.tool_budget > 12):
            raise ValueError("single task exceeds its plan bounds")
        if self.route == "cross" and len(self.domains) < 2:
            raise ValueError("cross task needs more than one domain")
        return self


def fake_model(prompt):
    # Deterministic structured output; no provider, token, or real model call.
    route = Route.model_validate({"route": prompt}).route
    domains = ["AG-BIZ"] if route == "single" else ["AG-ORDER", "AG-MQ"]
    plan = Plan(route=route, domains=domains, replans=0, tool_budget=12 if route=="single" else 30)
    return plan.route


def checked_dsn():
    dsn = os.environ["CAG0_PG_DSN"]
    parsed = conninfo_to_dict(dsn)
    assert parsed.get("host") == "127.0.0.1" and parsed.get("dbname") == "cag0_only"
    return dsn


class Store:
    def __init__(self):
        self.db = psycopg.connect(checked_dsn(), autocommit=True)

    def close(self):
        self.db.close()

    def version(self):
        return self.db.execute("SHOW server_version").fetchone()[0]

    def setup(self):
        statements = [
            "CREATE TABLE IF NOT EXISTS cag0_lease(task text primary key, epoch bigint not null)",
            "CREATE TABLE IF NOT EXISTS cag0_runtime(task text primary key, epoch bigint not null, state jsonb not null)",
            "CREATE TABLE IF NOT EXISTS cag0_jobs(task text primary key, action_id text not null, receipt jsonb)",
            "CREATE TABLE IF NOT EXISTS cag0_inbox(source text,event_id text,digest text,primary key(source,event_id))",
            "CREATE TABLE IF NOT EXISTS cag0_ingress_jobs(source text,event_id text,primary key(source,event_id))",
        ]
        for stmt in statements:
            self.db.execute(stmt)

    @contextmanager
    def guard(self, task):
        obtained = self.db.execute("SELECT pg_try_advisory_lock(hashtext(%s)::bigint)", (task,)).fetchone()[0]
        if not obtained:
            yield None
            return
        try:
            epoch = self.db.execute(
                "INSERT INTO cag0_lease VALUES (%s,1) ON CONFLICT(task) DO UPDATE "
                "SET epoch=cag0_lease.epoch+1 RETURNING epoch", (task,)).fetchone()[0]
            yield epoch
        finally:
            self.db.execute("SELECT pg_advisory_unlock(hashtext(%s)::bigint)", (task,))

    def epoch(self, task):
        row = self.db.execute("SELECT epoch FROM cag0_lease WHERE task=%s", (task,)).fetchone()
        return row[0] if row else 0

    def load(self, task):
        row = self.db.execute("SELECT state FROM cag0_runtime WHERE task=%s", (task,)).fetchone()
        return row[0] if row else None

    def put(self, task, epoch, state):
        with self.db.transaction():
            current = self.db.execute("SELECT epoch FROM cag0_lease WHERE task=%s FOR UPDATE", (task,)).fetchone()
            if not current or current[0] != epoch:
                return False
            self.db.execute(
                "INSERT INTO cag0_runtime VALUES (%s,%s,%s::jsonb) ON CONFLICT(task) DO UPDATE "
                "SET epoch=excluded.epoch,state=excluded.state", (task, epoch, json.dumps(state)))
        return True

    def queue(self, task, action):
        self.db.execute("INSERT INTO cag0_jobs VALUES (%s,%s,NULL) ON CONFLICT(task) DO NOTHING", (task, action))
        assert self.job(task)[0] == action

    def job(self, task):
        return self.db.execute("SELECT action_id,receipt FROM cag0_jobs WHERE task=%s", (task,)).fetchone()

    def receipt(self, task, result):
        self.db.execute("UPDATE cag0_jobs SET receipt=%s::jsonb WHERE task=%s", (json.dumps(result), task))

    def ingest(self, source, eid, digest):
        with self.db.transaction():
            written = self.db.execute(
                "INSERT INTO cag0_inbox VALUES (%s,%s,%s) ON CONFLICT DO NOTHING RETURNING event_id",
                (source, eid, digest)).fetchone()
            old = self.db.execute("SELECT digest FROM cag0_inbox WHERE source=%s AND event_id=%s",
                                  (source, eid)).fetchone()[0]
            if old != digest:
                raise ValueError("conflicting event identity")
            self.db.execute("INSERT INTO cag0_ingress_jobs VALUES (%s,%s) ON CONFLICT DO NOTHING", (source, eid))
        return bool(written)

    def ingress_count(self, source, eid):
        return self.db.execute("SELECT count(*) FROM cag0_ingress_jobs WHERE source=%s AND event_id=%s",
                               (source, eid)).fetchone()[0]


def make_store():
    if os.environ.get("CAG0_BACKEND") == "mysql":
        from mysql_store import MysqlStore
        return MysqlStore()
    return Store()


def proposed(rest, task, crash):
    Candidate.model_validate({"actionType": "OUTBOX_REPLAY", "eventType": "seckill.entitlement.requested",
                              "eventId": "synthetic-event"})
    if crash == "before_proposal":
        os._exit(71)
    result = rest.propose(task)
    if crash == "after_proposal":
        os._exit(72)
    return result["actionId"]


def merge(left, right):
    return dict(left or {}, **(right or {}))


class GraphState(TypedDict, total=False):
    task: str
    prompt: str
    route: str
    trace: Annotated[list[str], operator.add]
    evidence: Annotated[dict, merge]
    action: str
    decision: str
    phase: str
    result: str


def make_graph(saver, store, rest, crash):
    from langgraph.graph import StateGraph, START, END
    from langgraph.types import interrupt

    def route(s):
        decision = fake_model(s["prompt"])
        return {"route": decision, "trace": ["Router"] + (["Orchestrator"] if decision == "cross" else [])}

    def business(s):
        return {"evidence": {"business": rest.read(s["task"], "business")},
                "trace": ["AG-BIZ"], "result": "SUCCEEDED", "phase": "DONE"}

    def order(s):
        return {"evidence": {"order": rest.read(s["task"], "order")}, "trace": ["AG-ORDER"]}

    def mq(s):
        time.sleep(.25)  # deterministic test scheduling; order can finish before injected MQ error
        return {"evidence": {"mq": rest.read(s["task"], "mq")}, "trace": ["AG-MQ"]}

    def combine(s):
        assert set(s["evidence"]) >= {"order", "mq"}
        return {"trace": ["Join"]}

    def propose(s):
        return {"action": proposed(rest, s["task"], crash), "trace": ["Proposal"], "phase": "WAIT_APPROVAL"}

    def approval(s):
        interrupt({"phase": "WAIT_APPROVAL", "action": s["action"]})
        return {"trace": ["WakeApproval"]}

    def validate(s):
        decision = rest.status(s["action"])["state"]
        return {"decision": decision, "trace": ["CheckJavaDecision"]}

    def decide(s):
        if s["decision"] in {"APPROVED", "ACCEPTED"}:
            return "schedule"
        if s["decision"] in {"REJECTED", "EXPIRED", "CANCELLED", "INVALIDATED"}:
            return "reject"
        return "approval"

    def reject(s):
        return {"result": "PARTIAL", "phase": "DONE"}

    def schedule(s):
        store.queue(s["task"], s["action"])
        return {"phase": "WAIT_RECEIPT", "trace": ["ScheduleExecutor"]}

    def wait_receipt(s):
        interrupt({"phase": "WAIT_RECEIPT", "action": s["action"]})
        return {"trace": ["WakeReceipt"]}

    def verify(s):
        actual = rest.status(s["action"])
        job = store.job(s["task"])
        if actual["state"] != "ACCEPTED" or not job or not job[1]:
            return {"phase": "WAIT_RECEIPT"}
        evidence = rest.read(s["task"], "verify")
        return {"phase": "DONE", "result": "SUCCEEDED" if evidence["entitlements"] == 1 else "PARTIAL",
                "trace": ["Verify"], "evidence": {"verify": evidence}}

    g = StateGraph(GraphState)
    g.add_node("classify", route)
    for name, fn in locals().copy().items():
        if name in {"business", "order", "mq", "combine", "propose", "approval",
                    "validate", "reject", "schedule", "wait_receipt", "verify"}:
            g.add_node(name, fn)
    g.add_edge(START, "classify")
    g.add_conditional_edges("classify", lambda s: ["order", "mq"] if s["route"] == "cross" else ["business"],
                            ["order", "mq", "business"])
    g.add_edge("business", END)
    g.add_edge(["order", "mq"], "combine")
    g.add_edge("combine", "propose")
    g.add_edge("propose", "approval")
    g.add_edge("approval", "validate")
    g.add_conditional_edges("validate", decide, ["schedule", "reject", "approval"])
    g.add_edge("reject", END)
    g.add_edge("schedule", "wait_receipt")
    g.add_edge("wait_receipt", "verify")
    g.add_conditional_edges("verify", lambda s: END if s["phase"] == "DONE" else "wait_receipt",
                            [END, "wait_receipt"])
    return g.compile(checkpointer=saver)


def lang_step(store, rest, args):
    from langgraph.checkpoint.postgres import PostgresSaver
    from langgraph.types import Command
    with PostgresSaver.from_conn_string(checked_dsn()) as saver:
        graph = make_graph(saver, store, rest, args.crash)
        cfg = {"configurable": {"thread_id": args.task}}
        state = graph.get_state(cfg)
        if args.op == "start" and not state.values:
            graph.invoke({"task": args.task, "prompt": args.route, "trace": [], "evidence": {}}, cfg, durability="sync")
        elif args.op == "wake":
            if state.interrupts:
                graph.invoke(Command(resume="synthetic-notification-reference"), cfg, durability="sync")
        elif state.next and not state.interrupts:
            graph.invoke(None, cfg, durability="sync")
        state = graph.get_state(cfg)
        if args.crash == "after_interrupt" and state.interrupts:
            os._exit(73)
        return dict(state.values, checkpointId=state.config["configurable"].get("checkpoint_id"),
                    waiting=bool(state.interrupts))


def self_step(store, rest, args, epoch):
    """Comparable limited FSM, not a general-purpose graph engine or MySQL validation."""
    task = args.task
    s = store.load(task)
    def save():
        assert store.put(task, epoch, s), "lost fencing token"
    if s is None:
        assert args.op == "start"
        route = fake_model(args.route)
        s = {"task": task, "route": route, "trace": ["Router"], "evidence": {}, "phase": "READ"}
        if route == "cross":
            s["trace"].append("Orchestrator")
        save()
    if s["phase"] == "READ":
        if s["route"] == "single":
            s["evidence"]["business"] = rest.read(task, "business")
            s.update(result="SUCCEEDED", phase="DONE")
            s["trace"].append("AG-BIZ")
            save()
        else:
            pending = [key for key in ("order", "mq") if key not in s["evidence"]]
            def query(key):
                if key == "mq":
                    time.sleep(.25)
                return rest.read(task, key)
            errors = []
            with ThreadPoolExecutor(max_workers=2) as pool:
                jobs = {pool.submit(query, k): k for k in pending}
                for f in as_completed(jobs):
                    k = jobs[f]
                    try:
                        s["evidence"][k] = f.result()
                        s["trace"].append({"order": "AG-ORDER", "mq": "AG-MQ"}[k])
                        save()
                    except Exception as e:
                        errors.append(e)
            if errors:
                raise errors[0]
            s["trace"].append("Join")
            s["phase"] = "PROPOSE"
            save()
    if s["phase"] == "PROPOSE":
        s["action"] = proposed(rest, task, args.crash)
        s["phase"] = "WAIT_APPROVAL"
        s["trace"].append("Proposal")
        save()
        if args.crash == "after_interrupt":
            os._exit(73)
        return s
    if s["phase"] == "WAIT_APPROVAL" and args.op == "wake":
        actual = rest.status(s["action"])["state"]
        s["trace"] += ["WakeApproval", "CheckJavaDecision"]
        if actual in {"REJECTED", "EXPIRED", "CANCELLED", "INVALIDATED"}:
            s.update(phase="DONE", result="PARTIAL")
        elif actual in {"APPROVED", "ACCEPTED"}:
            store.queue(task, s["action"])
            s["phase"] = "WAIT_RECEIPT"
            s["trace"].append("ScheduleExecutor")
        save()
        return s
    if s["phase"] == "WAIT_RECEIPT" and args.op == "wake":
        job = store.job(task)
        actual = rest.status(s["action"])
        if job and job[1] and actual["state"] == "ACCEPTED":
            evidence = rest.read(task, "verify")
            s["evidence"]["verify"] = evidence
            s.update(phase="DONE", result="SUCCEEDED" if evidence["entitlements"] == 1 else "PARTIAL")
            s["trace"] += ["WakeReceipt", "Verify"]
            save()
    if args.crash == "after_interrupt" and s["phase"] in {"WAIT_APPROVAL", "WAIT_RECEIPT"}:
        os._exit(73)
    return s


def executor(store, rest, args):
    job = store.job(args.task)
    if not job:
        return {"result": "NO_JOB"}
    aid, receipt = job
    actual = rest.status(aid, "executor")
    if actual["state"] == "APPROVED":
        try:
            actual = rest.act(aid, "executor", "execute")
        except OSError:
            # Response may be lost after acceptance; query authoritative synthetic receipt first.
            actual = rest.status(aid, "executor")
        if args.crash == "after_execute":
            os._exit(74)
    if actual["state"] == "ACCEPTED":
        store.receipt(args.task, actual)
        return {"result": "ACCEPTED", "action": aid}
    return {"result": "NOT_APPROVED"}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--engine", choices=["langgraph", "self"], required=True)
    parser.add_argument("--task", required=True)
    parser.add_argument("--op", choices=["start", "continue", "wake", "executor", "hold"], required=True)
    parser.add_argument("--route", choices=["single", "cross"], default="cross")
    parser.add_argument("--crash", default="")
    args = parser.parse_args()
    store = make_store()
    if os.environ.get("CAG0_BACKEND") == "mysql" and args.engine != "self":
        raise ValueError("LangGraph candidate requires PostgreSQL in this PoC")
    rest = Rest(os.environ["CAG0_MOCK_URL"])
    begin = time.perf_counter()
    try:
        with store.guard(args.task) as epoch:
            if epoch is None:
                result = {"result": "BUSY"}
            elif args.op == "hold":
                time.sleep(15)
                result = {"result": "HELD"}
            elif args.op == "executor":
                result = executor(store, rest, args)
            elif args.engine == "langgraph":
                result = lang_step(store, rest, args)
                assert store.put(args.task, epoch, result)
            else:
                result = self_step(store, rest, args, epoch)
            memory = psutil.Process().memory_info()
            print(json.dumps({"value": result, "pid": os.getpid(),
                              "elapsedMs": round((time.perf_counter()-begin)*1000, 2),
                              "cpuSeconds": round(time.process_time(), 4),
                              "rssMiB": round(memory.rss / 2**20, 2),
                              "peakWorkingSetMiB": round(getattr(memory, "peak_wset", memory.rss)/2**20, 2)}))
    finally:
        store.close()


if __name__ == "__main__":
    main()

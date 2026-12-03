"""Run both candidates against the same PostgreSQL, HTTP double and synthetic fixtures."""
import argparse
import hashlib
import importlib.metadata
import json
import os
from pathlib import Path
import statistics
import subprocess
import sys
import time
import traceback
import uuid
from urllib.error import HTTPError

import pika
from pydantic import ValidationError

from mock_java import MockJava, Rest
from poc import Candidate, Plan, Route, make_store, checked_dsn


def ensure(condition, detail):
    if not condition:
        raise AssertionError(detail)


class Suite:
    def __init__(self, engines):
        self.backend = os.environ.get("CAG0_BACKEND", "postgres")
        self.engines = engines
        self.store = make_store()
        self.store.setup()
        if "langgraph" in engines:
            ensure(self.backend == "postgres", "LangGraph requires PostgreSQL in this PoC")
            from langgraph.checkpoint.postgres import PostgresSaver
            with PostgresSaver.from_conn_string(checked_dsn()) as saver:
                saver.setup()
        self.mock = MockJava()
        self.rest = Rest(self.mock.url)
        self.env = dict(os.environ, CAG0_MOCK_URL=self.mock.url, PYTHONUTF8="1",
                        PYTHONDONTWRITEBYTECODE="1", LANGSMITH_TRACING="false",
                        LANGCHAIN_TRACING_V2="false")
        self.run = uuid.uuid4().hex[:10]
        self.results = []
        self.samples = []

    def task(self, engine, name):
        return f"{self.run}-{engine}-{name}"

    def command(self, engine, task, op, route="cross", crash=""):
        return [sys.executable, "-B", str(Path(__file__).with_name("poc.py")),
                "--engine", engine, "--task", task, "--op", op, "--route", route, "--crash", crash]

    def worker(self, engine, task, op, route="cross", crash="", expect=0):
        completed = subprocess.run(self.command(engine, task, op, route, crash),
                                   env=self.env, capture_output=True, text=True, encoding="utf8", timeout=35)
        if completed.returncode != expect:
            raise AssertionError(f"{engine}/{task}/{op}: exit {completed.returncode}, expected {expect}\n"
                                 f"{completed.stderr[-3500:]}\n{completed.stdout[-800:]}")
        if expect:
            return {"exit": completed.returncode, "stderr": completed.stderr[-1000:] if expect == 1 else ""}
        value = json.loads(completed.stdout.strip().splitlines()[-1])
        self.samples.append(dict(engine=engine, task=task, op=op, **{k:v for k,v in value.items() if k!="value"}))
        return value["value"]

    def count(self, task, name):
        return self.mock.counts[(task, name)]

    def denied(self, aid, role, op):
        try:
            self.rest.act(aid, role, op, {})
        except HTTPError as e:
            ensure(e.code in (403, 409), f"unexpected HTTP {e.code}")
            return
        raise AssertionError("synthetic forbidden request was accepted")

    def run_case(self, label, engine, case):
        begin = time.perf_counter()
        try:
            data = case(engine)
            result = {"id": label, "engine": engine, "status": "PASS", "evidence": data}
        except Exception:
            result = {"id": label, "engine": engine, "status": "FAIL", "error": traceback.format_exc()}
        result["seconds"] = round(time.perf_counter() - begin, 3)
        self.results.append(result)
        print(json.dumps(result, ensure_ascii=False), flush=True)

    def routing(self, engine):
        task = self.task(engine, "single")
        result = self.worker(engine, task, "start", "single")
        ensure(result["trace"] == ["Router", "AG-BIZ"], result)
        ensure(result["result"] == "SUCCEEDED" and self.count(task, "business") == 1, result)
        ensure(not self.store.job(task) and self.count(task, "proposal_calls") == 0, "single path side effect")
        cross = self.task(engine, "cross")
        result2 = self.worker(engine, cross, "start")
        ensure(set(result2["trace"]) >= {"Router", "Orchestrator", "AG-ORDER", "AG-MQ", "Join"}, result2)
        ensure(set(result2["evidence"]) == {"order", "mq"} and result2["phase"] == "WAIT_APPROVAL", result2)
        ensure(self.count(cross, "order") == self.count(cross, "mq") == 1, "unexpected read calls")
        return {"single": result["trace"], "cross": result2["trace"], "checkpoint": result2.get("checkpointId"),
                "domainReads": {"order": 1, "mq": 1}}

    def recovery(self, engine):
        task = self.task(engine, "recover")
        self.mock.fail_once.add((task, "mq"))
        fail = self.worker(engine, task, "start", expect=1)
        ensure("503" in fail["stderr"], "injected failure was not observed")
        ensure(self.count(task, "order") == 1 and self.count(task, "mq") == 1, "first branch counts")
        self.worker(engine, task, "continue", crash="before_proposal", expect=71)
        ensure(self.count(task, "order") == 1 and self.count(task, "mq") == 2, "successful branch reran")
        ensure(self.count(task, "proposal_calls") == 0, "proposal before crash")
        self.worker(engine, task, "continue", crash="after_proposal", expect=72)
        ensure(self.count(task, "proposals_created") == 1, "proposal not accepted before crash")
        self.worker(engine, task, "continue", crash="after_interrupt", expect=73)
        ensure(self.count(task, "proposal_calls") == 2 and self.count(task, "proposals_created") == 1, "proposal duplicated")
        result = self.worker(engine, task, "continue")
        ensure(result["phase"] == "WAIT_APPROVAL" and self.count(task, "execute_calls") == 0, result)
        return {"task": task, "orderReads": self.count(task, "order"), "mqReads": self.count(task, "mq"),
                "proposalCalls": self.count(task, "proposal_calls"), "logicalProposals": self.count(task, "proposals_created"),
                "abruptExitCodes": [71, 72, 73], "recoveredPhase": result["phase"],
                "checkpoint": result.get("checkpointId"), "executionsBeforeApproval": 0}

    def approval(self, engine):
        task = self.task(engine, "approve")
        initial = self.worker(engine, task, "start")
        aid = initial["action"]
        self.denied(aid, "executor", "execute")
        self.denied(aid, "read", "execute")
        pending = self.worker(engine, task, "wake")
        ensure(pending["phase"] == "WAIT_APPROVAL" and self.store.job(task) is None, pending)
        self.rest.act(aid, "human-operator", "submit")
        self.denied(aid, "human-operator", "decision")
        self.rest.act(aid, "human-admin", "decision", {"decision": "APPROVE"})
        self.rest.act(aid, "human-admin", "decision", {"decision": "APPROVE"})
        result = self.worker(engine, task, "wake")
        ensure(result["phase"] == "WAIT_RECEIPT" and self.store.job(task)[0] == aid, result)
        early = self.worker(engine, task, "wake")
        ensure(early["phase"] == "WAIT_RECEIPT" and self.count(task, "effects") == 0, early)
        self.mock.drop_once.add(task)
        self.worker(engine, task, "executor", crash="after_execute", expect=74)
        ensure(self.count(task, "effects") == 1 and self.store.job(task)[1] is None, "receipt loss not observed")
        self.worker(engine, task, "executor")
        self.worker(engine, task, "executor")  # duplicate job
        final = self.worker(engine, task, "wake")
        duplicate = self.worker(engine, task, "wake")
        ensure(final["result"] == duplicate["result"] == "SUCCEEDED", final)
        ensure(final["evidence"]["verify"]["entitlements"] == 1, final)
        ensure(self.count(task, "execute_calls") == self.count(task, "effects") == 1, "extra synthetic write")
        return {"task": task, "actionId": aid, "unauthorizedEffects": 0, "approvedCalls": 1, "effects": 1,
                "verifiedEntitlements": 1, "transportResponseDropped": True, "executorAbruptExit": 74,
                "receipt": self.store.job(task)[1]["state"], "duplicateWake": duplicate["result"]}

    def reject_expire(self, engine):
        outcomes = {}
        for decision in ("REJECTED", "EXPIRED", "INVALIDATED"):
            task = self.task(engine, decision.lower())
            result = self.worker(engine, task, "start")
            aid = result["action"]
            self.rest.act(aid, "human-operator", "submit")
            if decision == "REJECTED":
                self.rest.act(aid, "human-admin", "decision", {"decision": "REJECT"})
            else:
                with self.mock.lock:
                    self.mock.actions[aid]["state"] = decision  # synthetic expiry / invalidation
            result = self.worker(engine, task, "wake")
            ensure(result["result"] == "PARTIAL" and self.store.job(task) is None, result)
            self.denied(aid, "executor", "execute")
            ensure(self.count(task, "effects") == 0, decision)
            outcomes[decision] = result["result"]
        return {"outcomes": outcomes, "effects": 0}

    def concurrent(self, engine):
        task = self.task(engine, "lease")
        p = subprocess.Popen(self.command(engine, task, "hold"), env=self.env,
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        try:
            until = time.monotonic() + 10
            while self.store.epoch(task) == 0 and time.monotonic() < until:
                time.sleep(.1)
            old = self.store.epoch(task)
            ensure(old == 1, f"first worker never locked: {old}")
            other = self.worker(engine, task, "start", "single")
            ensure(other["result"] == "BUSY", other)
            p.kill()  # owned synthetic worker; abrupt process termination
            p.communicate(timeout=10)
            deadline = time.monotonic() + 8
            while True:
                result = self.worker(engine, task, "start", "single")
                if result["result"] != "BUSY" or time.monotonic() > deadline:
                    break
            ensure(result["result"] == "SUCCEEDED" and self.store.epoch(task) > old, result)
            ensure(not self.store.put(task, old, {"result": "STALE"}), "stale fence permitted")
            ensure(self.store.load(task)["result"] == "SUCCEEDED", "new result overwritten")
            return {"firstEpoch": old, "newEpoch": self.store.epoch(task), "secondWorkerWhileHeld": "BUSY",
                    "oldEpochWrite": "DENIED", "postCrash": result["result"],
                    "lock": "MySQL GET_LOCK" if self.backend == "mysql" else "PostgreSQL advisory lock"}
        finally:
            if p.poll() is None:
                p.kill()
                p.communicate(timeout=10)

    def schema(self, _engine):
        ensure(Route.model_validate({"route": "cross"}).route == "cross", "valid route")
        rejected = 0
        for cls, payload in [(Route, {"route": "unknown"}), (Route, {"route": "single", "approved": True}),
                             (Candidate, {"actionType": "OTHER", "eventType": "seckill.entitlement.requested",
                                          "eventId": "synthetic-event"}),
                             (Plan, {"route": "cross", "domains": ["AG-ORDER", "AG-MQ"], "replans": 2, "tool_budget": 30}),
                             (Plan, {"route": "cross", "domains": ["AG-ORDER", "AG-MQ", "AG-SYS", "AG-BIZ"], "replans": 1, "tool_budget": 30}),
                             (Plan, {"route": "single", "domains": ["AG-BIZ"], "replans": 0, "tool_budget": 13})]:
            try:
                cls.model_validate(payload)
            except ValidationError:
                rejected += 1
        ensure(rejected == 6, rejected)
        return {"invalidStructuredOutputsRejected": rejected, "realModelCalls": 0, "providerCost": 0}

    def rabbit(self, _engine):
        port = int(os.environ["CAG0_MQ_PORT"])
        params = pika.ConnectionParameters("127.0.0.1", port, "/",
                                          pika.PlainCredentials("cag0", "cag0-synthetic"),
                                          connection_attempts=2, retry_delay=1, socket_timeout=5)
        queue = "cag0.synthetic." + self.run
        eid = self.run + "-notice"
        payload = json.dumps({"eventId": eid, "type": "agent.approval.decided", "version": 1}).encode()
        digest = hashlib.sha256(payload).hexdigest()
        conn = pika.BlockingConnection(params)
        try:
            channel = conn.channel()
            channel.queue_declare(queue=queue, durable=True)
            channel.confirm_delivery()
            channel.basic_publish(exchange="", routing_key=queue, body=payload,
                                  properties=pika.BasicProperties(delivery_mode=2, message_id=eid), mandatory=True)
            method, _, body = channel.basic_get(queue, auto_ack=False)
            ensure(method is not None and body == payload, "initial broker delivery missing")
            ensure(self.store.ingest("rabbit-test", eid, digest), "first event not inserted")
        finally:
            conn.close()  # after PG commit, before ACK: real broker redelivery
        conn2 = pika.BlockingConnection(params)
        try:
            ch = conn2.channel()
            until = time.monotonic() + 8
            while True:
                method2, props, body2 = ch.basic_get(queue, auto_ack=False)
                if method2 or time.monotonic() > until:
                    break
                time.sleep(.1)
            ensure(method2 and method2.redelivered and props.message_id == eid and body2 == payload, "no broker redelivery")
            ensure(not self.store.ingest("rabbit-test", eid, digest), "duplicate ingress inserted")
            ch.basic_ack(method2.delivery_tag)
            ensure(self.store.ingress_count("rabbit-test", eid) == 1, "duplicate logical job")
            try:
                self.store.ingest("rabbit-test", eid, "different")
                raise AssertionError("conflicting event accepted")
            except ValueError:
                pass
            ch.queue_delete(queue=queue)
            return {"brokerRedelivered": True, "inboxLogicalJobs": 1, "conflict": "DENIED", "ackAfterCommit": True}
        finally:
            conn2.close()

    def report(self):
        versions = {n: importlib.metadata.version(n) for n in
                    ["langgraph", "langgraph-checkpoint", "langgraph-checkpoint-postgres",
                     "psycopg", "pika", "pydantic", "psutil"]}
        summary = {}
        if self.backend == "mysql":
            versions["PyMySQL"] = importlib.metadata.version("PyMySQL")
        for engine in self.engines:
            worker = [s for s in self.samples if s["engine"] == engine and s["op"] != "executor"]
            summary[engine] = {"successfulWorkerSamples": len(worker),
                               "medianMs": round(statistics.median(s["elapsedMs"] for s in worker), 2) if worker else None,
                               "maxRSSMiB": max((s["rssMiB"] for s in worker), default=None),
                               "maxPeakWorkingSetMiB": max((s["peakWorkingSetMiB"] for s in worker), default=None)}
        return {"runId": self.run, "python": sys.version.split()[0], "platform": sys.platform,
                "storage": self.backend, "databaseVersion": self.store.version(),
                "versions": versions, "results": self.results, "workerObservations": self.samples,
                "summary": summary, "realModelCalls": 0, "realBusinessCalls": 0,
                "pass": sum(x["status"] == "PASS" for x in self.results),
                "fail": sum(x["status"] == "FAIL" for x in self.results)}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--engines", nargs="+", choices=["langgraph", "self"], default=["langgraph", "self"])
    args = parser.parse_args()
    suite = Suite(args.engines)
    try:
        for engine in args.engines:
            for label, case in (("C0-01", suite.routing), ("C0-02", suite.recovery),
                                ("C0-03a", suite.approval), ("C0-03b", suite.reject_expire),
                                ("C0-04a", suite.concurrent), ("C0-05", suite.schema)):
                suite.run_case(label, engine, case)
        suite.run_case("C0-04b", "shared", suite.rabbit)
        report = suite.report()
        args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf8")
        print(f"PASS={report['pass']} FAIL={report['fail']}", flush=True)
        raise SystemExit(bool(report["fail"]))
    finally:
        suite.mock.close()
        suite.store.close()


if __name__ == "__main__":
    main()

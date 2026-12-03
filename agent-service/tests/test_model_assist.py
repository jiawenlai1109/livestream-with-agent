import asyncio
import json
import os
import time
import unittest
import uuid
from datetime import datetime, timedelta, timezone
from unittest.mock import patch

import httpx

from agent_runtime.config import Settings
from agent_runtime.model_assist import ChatProvider, ModelAssistant, ProviderSettings, configured_assistant
from agent_runtime.store import Store
from agent_runtime.worker import run_one


ORDER = {
    "status": "SUCCEEDED",
    "evidence": [{
        "classification": "CONFIRMED_INCONSISTENCY",
        "reason": "internal-text",
        "data": {"kind": "recharge", "complete": True, "order_id": "internal-order-id",
                 "order": [{"credited_coins": 990, "payable_fen": 990, "user_id": "internal-user"}],
                 "payments": [{"currency": "CNY", "amount_fen": 990, "outcome": "OK", "result": "SUCCEEDED"}],
                 "ledger": [{"entry_type": "RECHARGE", "delta_coins": 950}]},
    }],
}
MQ = {
    "status": "PARTIAL",
    "evidence": [{"classification": "PUBLISH_EXHAUSTED",
                  "data": {"event_id": "internal-event-1", "aggregate_id": "internal-order-id",
                           "status": "DEAD", "attempts": 8, "consumed_at": None}}],
    "suggestions": [],
}


def completion(output=None, *, finish="stop", wrapped=False):
    output = output or {"focus": "E1", "evidence": ["E1"], "followUp": None}
    content = json.dumps(output)
    if wrapped:
        fence = chr(96) * 3
        content = f"{fence}json\n{content}\n{fence}"
    return httpx.Response(200, json={"choices": [{"finish_reason": finish, "message": {"content": content}}]})


class ModelCases(unittest.TestCase):
    def run_assist(self, handler, domain="ORDER", report=ORDER, filters=None, query=None, charge=None, **changes):
        settings = ProviderSettings("https://compatible.test/api/v1", "configured-model", "disposable",
                                    **changes)
        assistant = ModelAssistant(ChatProvider(settings, httpx.MockTransport(handler)))
        output = assistant.enhance(
            domain, report, filters if filters is not None else {"kind": "recharge", "orderId": "internal-order-id"},
            ["get_event_trace"], query or (lambda *_: self.fail("unexpected supplemental query")),
            charge or (lambda: "CHARGED"), time.monotonic() + 15,
        )
        return output, assistant

    def test_compatible_json_mode_uses_only_bounded_facts(self):
        def inspect(request):
            self.assertEqual(request.url.path, "/api/v1/chat/completions")
            self.assertEqual(request.headers["Authorization"], "Bearer disposable")
            body = json.loads(request.content)
            self.assertEqual(body["model"], "configured-model")
            self.assertEqual(body["max_completion_tokens"], 512)
            self.assertEqual(body["response_format"], {"type": "json_object"})
            self.assertNotIn("tools", body)
            payload = json.loads(body["messages"][1]["content"])
            self.assertEqual(payload["facts"]["E1"]["values"]["expected_coins"], 990)
            self.assertEqual(payload["facts"]["E1"]["values"]["ledger_coins"], 950)
            for secret in ("internal-text", "internal-order-id", "internal-user", "disposable"):
                self.assertNotIn(secret, request.content.decode())
            return completion()
        result, _ = self.run_assist(inspect, token_field="max_completion_tokens", json_mode=True)
        self.assertEqual(result["status"], "ENHANCED")
        self.assertIn("950", result["evidence"][0])
        self.assertNotIn("status", result["title"])

    def test_compatible_text_mode_handles_fenced_json_without_optional_parameters(self):
        def inspect(request):
            body = json.loads(request.content)
            self.assertNotIn("response_format", body)
            self.assertEqual(body["max_tokens"], 512)
            return completion(wrapped=True)
        self.assertEqual(self.run_assist(inspect)[0]["status"], "ENHANCED")

    def test_responses_output_uses_same_decision_as_chat(self):
        def inspect(request):
            self.assertEqual(request.url.path, "/api/v1/responses")
            body = json.loads(request.content)
            self.assertEqual(body["max_output_tokens"], 512)
            self.assertIs(body["store"], False)
            self.assertEqual(body["text"], {"format":{"type":"json_object"}})
            self.assertNotIn("tools", body)
            self.assertNotIn("previous_response_id", body)
            self.assertEqual([item["role"] for item in body["input"]], ["system", "user"])
            return httpx.Response(200, json={"status":"completed", "output":[
                {"type":"reasoning","content":[{"type":"reasoning_text","text":"not retained"}]},
                {"type":"message","role":"assistant","status":"completed","content":[
                    {"type":"output_text","text":"{\"focus\":\"E1\","},
                    {"type":"output_text","text":"\"evidence\":[\"E1\"],\"followUp\":null}"},
                ]},
            ]})
        result, _ = self.run_assist(inspect, api_format="responses", json_mode=True)
        self.assertEqual(result["status"], "ENHANCED")
        self.assertNotIn("not retained", json.dumps(result))

    def test_responses_rejects_incomplete_refusal_and_native_tool_calls(self):
        for body in (
            {"status":"incomplete","output":[]},
            {"status":"completed","output":[{"type":"function_call","name":"unexpected"}]},
            {"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"refusal"}]}]},
        ):
            result, _ = self.run_assist(lambda _: httpx.Response(200, json=body), api_format="responses")
            self.assertEqual(result["reason"], "INVALID_OUTPUT")
            self.assertEqual(result["calls"], 2)

    def test_priority_guard_repairs_choice_ignoring_known_anomaly(self):
        result = {**ORDER, "evidence": [{"classification":"NORMAL", "data":{"kind":"gift"}}, *ORDER["evidence"]]}
        calls = []
        def reply(_):
            focus = "E1" if not calls else "E2"
            calls.append(focus)
            return completion({"focus":focus,"evidence":[focus],"followUp":None})
        enriched, _ = self.run_assist(reply, report=result)
        self.assertEqual(enriched["title"], "已确认记录不一致")
        self.assertEqual(calls, ["E1", "E2"])

    def test_already_used_follow_up_is_not_dispatched(self):
        assistant = ModelAssistant(ChatProvider(ProviderSettings("https://compatible.test", "configured", "disposable"),
            httpx.MockTransport(lambda _: completion({"focus":"E1","evidence":["E1"],"followUp":"E1"}))))
        result = assistant.enhance("MQ", MQ, {"eventId":"internal-event-1"}, ["get_event_trace"],
            lambda *_: self.fail("follow up has already been used"), lambda:"CHARGED", time.monotonic()+15,
            claim_follow_up=lambda:"EXHAUSTED")
        self.assertEqual(result["reason"], "FOLLOW_UP_ALREADY_USED")

    def test_model_selects_one_authorized_business_event_and_synthesizes_its_update(self):
        calls, reads = [], []

        def decide(request):
            payload = json.loads(json.loads(request.content)["messages"][1]["content"])
            calls.append(payload)
            self.assertNotIn("internal-event-1", request.content.decode())
            if len(calls) == 1:
                self.assertEqual(list(payload["available_follow_ups"]), ["E1"])
                return completion({"focus": "E1", "evidence": ["E1"], "followUp": "E1"})
            self.assertEqual(payload["available_follow_ups"], {})
            self.assertEqual(payload["facts"]["E2"]["finding"], "CONSUMED")
            return completion({"focus": "E2", "evidence": ["E2"], "followUp": None})

        def query(tool, filters):
            reads.append((tool, filters))
            return {"complete": True, "items": [{"event_id": "internal-event-1", "status": "SENT",
                                                  "consumed_at": "2026-12-01T00:00:00Z"}]}

        result, _ = self.run_assist(decide, "MQ", MQ, {"eventId": "internal-event-1"}, query)
        self.assertEqual(reads, [("get_event_trace", {"eventId": "internal-event-1"})])
        self.assertEqual(result["followUp"]["title"], "已有消费记录")
        self.assertIn("业务记录", result["nextStep"])
        self.assertEqual(result["calls"], 2)
        self.assertEqual(MQ["evidence"][0]["classification"], "PUBLISH_EXHAUSTED")

    def test_order_follow_up_reads_only_the_order_selected_from_the_authorized_batch(self):
        settings = ProviderSettings("https://compatible.test", "configured-model", "disposable")
        sent, reads = [], []
        def reply(request):
            payload = json.loads(json.loads(request.content)["messages"][1]["content"])
            sent.append(payload)
            return completion({"focus":"E1","evidence":["E1"],"followUp":"E1"}) if len(sent) == 1 else completion()
        def query(tool, filters):
            reads.append((tool, filters))
            data = {**ORDER["evidence"][0]["data"]}
            data["order"] = [dict(data["order"][0], status="PAID")]
            return {"complete":True, "items":[data]}
        assistant = ModelAssistant(ChatProvider(settings, httpx.MockTransport(reply)))
        result = assistant.enhance(
            "ORDER", ORDER, {"kind":"recharge","orderIds":["internal-order-id","other"]}, ["get_order_diagnostics"],
            query, lambda:"CHARGED", time.monotonic()+15,
        )
        self.assertEqual(reads, [("get_order_diagnostics", {"kind":"recharge","orderId":"internal-order-id"})])
        self.assertEqual(result["followUp"]["title"], "与初次诊断一致")
        self.assertEqual(result["reason"], "NO_NEW_EVIDENCE")
        self.assertEqual(result["calls"], 1)

    def test_unrelated_event_or_unregistered_action_is_not_executed(self):
        for reply in ({"focus": "E1", "evidence": ["E1"], "followUp": "E1"},
                      {"focus": "E1", "evidence": ["E1"], "followUp": None, "execute": True},
                      {"focus": "E1", "evidence": ["E1", "invented"], "followUp": None}):
            with self.subTest(reply=reply):
                output, _ = self.run_assist(lambda _: completion(reply), "MQ", MQ, {"eventId": "different"})
                self.assertEqual(output, {"status": "DEGRADED", "reason": "UNSUPPORTED_DECISION", "calls": 2})

    def test_follow_up_failure_keeps_evidence_and_does_not_retry_java(self):
        reads = []

        def fail_query(tool, filters):
            reads.append((tool, filters))
            raise TimeoutError()

        output = {"focus": "E1", "evidence": ["E1"], "followUp": "E1"}
        result, _ = self.run_assist(lambda _: completion(output), "MQ", MQ, {"eventId": "internal-event-1"}, fail_query)
        self.assertEqual(result["status"], "ENHANCED")
        self.assertEqual(result["reason"], "FOLLOW_UP_UNAVAILABLE")
        self.assertEqual(result["calls"], 1)
        self.assertEqual(len(reads), 1)
        self.assertNotIn("followUp", result)

    def test_follow_up_with_truncated_data_does_not_claim_an_outcome(self):
        first = {"focus": "E1", "evidence": ["E1"], "followUp": "E1"}
        result, _ = self.run_assist(lambda _: completion(first), "MQ", MQ, {"eventId": "internal-event-1"},
                                    lambda *_: {"complete": False, "items": []})
        self.assertEqual(result["reason"], "FOLLOW_UP_INCOMPLETE")
        self.assertEqual(result["followUp"]["title"], "补查结果不完整")
        self.assertEqual(result["calls"], 1)

    def test_bad_json_and_upstream_failure_have_only_one_recovery_attempt(self):
        for failure in (lambda: httpx.Response(200, text="broken"), lambda: httpx.Response(503)):
            sent = []
            def handler(request):
                sent.append(request)
                return failure() if len(sent) == 1 else completion()
            with self.subTest(failure=failure):
                self.assertEqual(self.run_assist(handler)[0]["calls"], 2)
                self.assertEqual(len(sent), 2)

    def test_truncated_refused_and_redirect_responses_degrade(self):
        for status, response in (
                ("INVALID_OUTPUT", lambda: completion(finish="length")),
                ("INVALID_OUTPUT", lambda: httpx.Response(200, json={"choices": [{"finish_reason":"stop", "message":{"refusal":"no"}}]})),
                ("PROVIDER_REJECTED", lambda: httpx.Response(307, headers={"Location": "https://other.test"}))):
            with self.subTest(status=status):
                result, _ = self.run_assist(lambda _: response())
                self.assertEqual(result["reason"], status)

    def test_rate_limit_and_credentials_short_circuit_without_another_call(self):
        for status, reason in ((429, "RATE_LIMITED"), (401, "CREDENTIAL_OR_QUOTA"), (402, "CREDENTIAL_OR_QUOTA")):
            sent = []
            def handler(request):
                sent.append(request)
                return httpx.Response(status, headers={"Retry-After": "20"})
            with self.subTest(status=status):
                result, assistant = self.run_assist(handler)
                self.assertEqual(result["reason"], reason)
                skipped = assistant.enhance("ORDER", ORDER, {}, [], None, None, time.monotonic() + 10)
                self.assertEqual(skipped["reason"], "CIRCUIT_OPEN")
                self.assertEqual(len(sent), 1)

    def test_total_time_bound_cancels_slow_provider(self):
        async def delayed(_):
            await asyncio.sleep(2)
            return completion()
        result, _ = self.run_assist(delayed, timeout=.25)
        self.assertEqual(result, {"status": "DEGRADED", "reason": "TIMEOUT", "calls": 1})

    def test_missing_evidence_or_budget_does_not_send_any_requests(self):
        def blocked(_):
            self.fail("unexpected provider request")
        self.assertEqual(self.run_assist(blocked, report={})[0]["reason"], "INSUFFICIENT_EVIDENCE")
        self.assertEqual(self.run_assist(blocked, charge=lambda: "EXHAUSTED")[0]["reason"], "BUDGET")

    def test_default_off_egress_gate_and_bad_config_do_not_fail_worker_startup(self):
        with patch.dict(os.environ, {}, clear=True):
            self.assertIsNone(configured_assistant())
            os.environ["AGENT_MODEL_ENABLED"] = "1"
            self.assertEqual(configured_assistant().configuration_reason, "EGRESS_NOT_APPROVED")
            os.environ["AGENT_MODEL_EGRESS_APPROVED"] = "1"
            self.assertEqual(configured_assistant().configuration_reason, "CONFIGURATION")


@unittest.skipUnless(os.getenv("AGENT_TEST_PG_DSN"), "isolated PostgreSQL not configured")
class ModelWorkerCases(unittest.TestCase):
    def setUp(self):
        dsn = os.environ["AGENT_TEST_PG_DSN"]
        self.store = Store(dsn)
        self.store.migrate()
        self.settings = Settings(dsn, "http://java.test", "read-only-client", "api-client")
        self.task = "000-model-" + str(uuid.uuid4())
        self.context = {
            "taskId":self.task, "status":"QUEUED", "domain":"ORDER", "grantId":"current-authority", "version":1,
            "filters":{"kind":"recharge","orderId":"internal-order-id"}, "allowedTools":[],
            "expiresAt":(datetime.now(timezone.utc) + timedelta(hours=2)).isoformat(),
        }

    def wake(self):
        self.store.ingest(json.dumps({
            "eventId":str(uuid.uuid4()), "eventType":"agent.task.requested", "version":1, "aggregateId":self.task,
            "occurredAt":datetime.now(timezone.utc).isoformat(), "payload":{"taskId":self.task,"grantId":"current-authority"},
        }).encode())

    def test_fallback_persists_result_and_trace_and_cannot_replace_authoritative_classification(self):
        self.wake()
        provider = ChatProvider(ProviderSettings("https://compatible.test", "configured-model", "disposable"),
                                httpx.MockTransport(lambda _: httpx.Response(429)))
        java = httpx.MockTransport(lambda _: httpx.Response(200, json=self.context))
        self.assertTrue(run_one(self.store, self.settings, "model", {"ORDER":lambda *_: ORDER}, java,
                                assistant=ModelAssistant(provider)))
        task = self.store.task(self.task)
        self.assertEqual(task["status"], "SUCCEEDED")
        self.assertEqual(task["result"]["evidence"], ORDER["evidence"])
        self.assertEqual(task["result"]["modelAssist"]["reason"], "RATE_LIMITED")
        self.assertIn("MODEL_ASSIST", [event["kind"] for event in self.store.events(self.task)])

    def test_call_budget_survives_fencing_and_is_refreshed_only_for_new_authorization(self):
        self.wake()
        old = self.store.claim("before", 60)
        self.assertEqual(self.store.spend_model(old, 1), "CHARGED")
        self.assertEqual(self.store.spend_model_follow_up(old, 1), "CHARGED")
        with self.store.connect() as connection:
            connection.execute("update agent_jobs set lease_until=now()-interval '1 second' where task_id=%s", (self.task,))
        new = self.store.claim("after", 60)
        self.assertEqual(self.store.spend_model(old, 1), "LEASE_LOST")
        self.assertEqual(self.store.spend_model_follow_up(old, 1), "LEASE_LOST")
        self.assertEqual(self.store.spend_model_follow_up(new, 1), "EXHAUSTED")
        self.assertEqual(self.store.spend_model(new, 1), "CHARGED")
        self.assertEqual(self.store.spend_model(new, 1), "EXHAUSTED")
        self.assertEqual(self.store.spend_model(new, 2), "CHARGED")
        self.assertEqual(self.store.spend_model_follow_up(new, 2), "CHARGED")
        self.assertTrue(self.store.finish(new, "PARTIAL", {}))

    def test_tool_counts_and_failure_are_durable_without_filter_values(self):
        self.wake()
        self.context["allowedTools"] = ["get_order_diagnostics"]
        def upstream(request):
            if request.url.path.endswith("/context"):
                return httpx.Response(200, json=self.context)
            if json.loads(request.content)["filters"]["orderId"] == "private-target":
                return httpx.Response(503)
            return httpx.Response(200, json={"items":[{}],"complete":False})
        def handler(filters, query):
            with self.assertRaises(httpx.HTTPStatusError):
                query("get_order_diagnostics", {"kind":"recharge","orderId":"private-target"})
            query("get_order_diagnostics", filters)
            return {"status":"PARTIAL","evidence":[]}
        self.assertTrue(run_one(self.store, self.settings, "trace", {"ORDER":handler}, httpx.MockTransport(upstream)))
        summary = self.store.execution_summary(self.task)
        self.assertEqual(summary["tool_calls"], 2)
        self.assertEqual(summary["distinct_tools"], 1)
        self.assertEqual(summary["tool_failed"], 1)
        self.assertEqual(summary["tool_partial"], 1)
        self.assertEqual(summary["tool_unfinished"], 0)
        events = self.store.events(self.task)
        self.assertNotIn("private-target", str(events))
        self.assertNotIn("current-authority", str(events))
        self.assertTrue(any(event["details"].get("httpStatus") == 503 for event in events))
        self.assertTrue(any(event["details"].get("itemCount") == 1 for event in events))

    def test_cancel_after_model_call_discards_enrichment(self):
        self.wake()
        def response(_):
            self.context["status"] = "CANCELLED"
            return completion()
        provider = ChatProvider(ProviderSettings("https://compatible.test", "configured-model", "disposable"),
                                httpx.MockTransport(response))
        java = httpx.MockTransport(lambda _: httpx.Response(200, json=self.context))
        self.assertTrue(run_one(self.store, self.settings, "model", {"ORDER":lambda *_: ORDER}, java,
                                assistant=ModelAssistant(provider)))
        self.assertNotIn("modelAssist", self.store.task(self.task)["result"])
        with self.store.connect() as c:
            c.execute("update agent_jobs set available_at=now() where task_id=%s", (self.task,))
        self.assertTrue(run_one(self.store, self.settings, "model", {"ORDER":lambda *_: ORDER}, java,
                                assistant=ModelAssistant(provider)))
        self.assertEqual(self.store.task(self.task)["status"], "CANCELLED")


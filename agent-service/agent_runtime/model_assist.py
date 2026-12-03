"""Optional model-assisted evidence prioritization with bounded calls and rule-report fallback."""

import asyncio
import json
import os
import re
import time
from dataclasses import dataclass, field
from pathlib import Path
from urllib.parse import urlsplit

import httpx

from .model_evidence import OBSERVATIONS, collect, follow_up_fact

MAX_CALLS = 2
MAX_RESPONSE_BYTES = 32_768
MAX_INPUT_BYTES = 8_192
JSON_FENCE = re.compile(r"^```(?:json)?\s*\n(.*?)\n```$", re.DOTALL | re.IGNORECASE)
SYSTEM = (
    "你为直播平台值班人员筛选诊断证据。按故障严重程度、证据完整性和是否能推进排查排序。"
    "区分付款、发布、消费和业务效果。原始记录缺失时不能推断结果。证据字段为 null 表示不可用。"
    "若初始信息不足且一个可补查项能澄清优先问题，选择这个项，否则返回 null。"
    "只能返回 JSON，例如 {\"focus\":\"E1\",\"evidence\":[\"E1\"],\"followUp\":null}。"
    "focus 是最值得优先处理的一条证据，evidence 必须包含 focus，最多三条；其余证据分开列示。"
    "followUp 是可补查项中的一个引用。禁止返回其他字段、命令、工具参数或任何业务动作。"
)


@dataclass(frozen=True)
class ProviderSettings:
    base_url: str
    model: str
    api_key: str = field(repr=False)
    timeout: float = 8.0
    max_tokens: int = 512
    token_field: str = "max_tokens"
    json_mode: bool = False
    api_format: str = "chat"

    @classmethod
    def from_env(cls):
        if os.environ.get("AGENT_MODEL_EGRESS_APPROVED") != "1":
            raise ValueError("EGRESS_NOT_APPROVED")
        base = os.getenv("AGENT_MODEL_BASE_URL", "").rstrip("/")
        endpoint = urlsplit(base)
        model, key = os.getenv("AGENT_MODEL_NAME", ""), os.getenv("AGENT_MODEL_API_KEY", "")
        secret_path = os.getenv("AGENT_MODEL_API_KEY_FILE", "")
        if key and secret_path:
            raise ValueError("CONFIGURATION")
        if secret_path:
            with Path(secret_path).open(encoding="utf-8") as stream:
                key = stream.read(4097).strip()
        timeout = float(os.getenv("AGENT_MODEL_TIMEOUT_SECONDS", "8"))
        tokens = int(os.getenv("AGENT_MODEL_MAX_TOKENS", "512"))
        field_name = os.getenv("AGENT_MODEL_TOKEN_FIELD", "max_tokens")
        json_mode = os.getenv("AGENT_MODEL_JSON_MODE", "0")
        api_format = os.getenv("AGENT_MODEL_API_FORMAT", "chat")
        if (endpoint.scheme != "https" or not endpoint.hostname or endpoint.username is not None
                or endpoint.password is not None or endpoint.query or endpoint.fragment or not model or len(model) > 128
                or not key or len(key) > 4096 or any(char.isspace() for char in key) or not 1 <= timeout <= 12 or not 128 <= tokens <= 2048
                or field_name not in ("max_tokens", "max_completion_tokens") or json_mode not in ("0", "1")
                or api_format not in ("chat", "responses")):
            raise ValueError("CONFIGURATION")
        return cls(base, model, key, timeout, tokens, field_name, json_mode == "1", api_format)


class ModelFailure(Exception):
    def __init__(self, reason, *, retry=False, cooldown=0):
        super().__init__(reason)
        self.reason, self.retry, self.cooldown = reason, retry, cooldown


class ChatProvider:
    def __init__(self, settings, transport=None):
        self.settings = settings
        self.transport = transport
        self.failures = 0
        self.open_until = 0.0

    async def request(self, data, seconds, repair):
        settings = self.settings
        message = SYSTEM + (" 上次未通过校验。必须严格按示例的字段名和本次证据的引用重新返回 JSON。" if repair else "")
        user_content = json.dumps(data, ensure_ascii=False, allow_nan=False)
        messages = [{"role": "system", "content": message}, {"role": "user", "content": user_content}]
        if settings.api_format == "responses":
            path = "/responses"
            body = {"model": settings.model, "input": [dict(item, type="message") for item in messages],
                    "max_output_tokens": settings.max_tokens, "store": False}
            if settings.json_mode:
                body["text"] = {"format": {"type": "json_object"}}
        else:
            path = "/chat/completions"
            body = {"model": settings.model, settings.token_field: settings.max_tokens, "messages": messages}
            if settings.json_mode:
                body["response_format"] = {"type": "json_object"}
        try:
            async with asyncio.timeout(seconds), httpx.AsyncClient(
                    timeout=seconds, trust_env=False, follow_redirects=False, transport=self.transport,
                    headers={"Authorization": "Bearer " + settings.api_key}) as client:
                async with client.stream("POST", settings.base_url + path, json=body) as response:
                    status = response.status_code
                    if status == 429:
                        retry_after = response.headers.get("Retry-After", "")
                        delay = max(30, min(int(retry_after), 300)) if re.fullmatch(r"\d{1,5}", retry_after) else 30
                        raise ModelFailure("RATE_LIMITED", cooldown=delay)
                    if status in (401, 402, 403):
                        raise ModelFailure("CREDENTIAL_OR_QUOTA", cooldown=60)
                    if status >= 500:
                        raise ModelFailure("PROVIDER_UNAVAILABLE", retry=True)
                    if status != 200:
                        raise ModelFailure("PROVIDER_REJECTED", cooldown=30)
                    content = bytearray()
                    async for chunk in response.aiter_bytes():
                        if len(content) + len(chunk) > MAX_RESPONSE_BYTES:
                            raise ModelFailure("INVALID_OUTPUT")
                        content.extend(chunk)
        except (TimeoutError, httpx.TimeoutException) as exc:
            raise ModelFailure("TIMEOUT") from exc
        except httpx.HTTPError as exc:
            raise ModelFailure("PROVIDER_UNAVAILABLE", retry=True) from exc

        try:
            envelope = json.loads(content)
            if settings.api_format == "responses":
                answer = self.responses_text(envelope).strip()
            else:
                choice = envelope["choices"][0]
                message = choice["message"]
                if choice.get("finish_reason") != "stop" or message.get("tool_calls") or message.get("refusal"):
                    raise ValueError("incomplete or refused")
                answer = message["content"].strip()
            fenced = JSON_FENCE.fullmatch(answer)
            return json.loads(fenced[1] if fenced else answer)
        except (AttributeError, TypeError, ValueError, KeyError, IndexError) as exc:
            raise ModelFailure("INVALID_OUTPUT", retry=True) from exc

    @staticmethod
    def responses_text(envelope):
        if envelope["status"] != "completed" or envelope.get("error"):
            raise ValueError("response incomplete")
        parts = []
        for item in envelope["output"]:
            if item["type"] == "reasoning":
                continue
            if item["type"] != "message" or item["role"] != "assistant" or item.get("status", "completed") != "completed":
                raise ValueError("non-message output")
            for part in item["content"]:
                if part["type"] != "output_text" or not isinstance(part["text"], str):
                    raise ValueError("text output unavailable")
                parts.append(part["text"])
        if not parts:
            raise ValueError("output text unavailable")
        return "".join(parts)

    def success(self):
        self.failures = 0
        self.open_until = 0.0

    def fail(self, failure):
        if failure.reason in ("BUDGET", "DEADLINE"):
            return
        self.failures += 1
        if failure.cooldown or self.failures >= 2:
            self.open_until = time.monotonic() + (failure.cooldown or 30)


def valid_decision(output, facts, options):
    if not isinstance(output, dict) or set(output) != {"focus", "evidence", "followUp"}:
        return False
    focus, evidence, follow_up = output["focus"], output["evidence"], output["followUp"]
    return (isinstance(focus, str) and focus in facts and isinstance(evidence, list)
            and 1 <= len(evidence) <= 3 and all(isinstance(key, str) and key in facts for key in evidence)
            and len(evidence) == len(set(evidence)) and focus in evidence
            and (follow_up is None or isinstance(follow_up, str) and follow_up in options))


class ModelAssistant:
    def __init__(self, provider=None, reason="CONFIGURATION"):
        self.provider = provider
        self.configuration_reason = reason

    def enhance(self, domain, result, filters, allowed, query, charge, deadline, audit=None, claim_follow_up=None):
        calls = 0

        def degraded(reason):
            return {"status": "DEGRADED", "reason": reason, "calls": calls}

        if self.provider is None:
            return degraded(self.configuration_reason)
        if time.monotonic() < self.provider.open_until:
            return degraded("CIRCUIT_OPEN")

        started = time.monotonic()
        stop = min(deadline, started + self.provider.settings.timeout)

        def decide(facts, options, stage="INITIAL"):
            repair = stage == "REPAIR"
            nonlocal calls
            data = {"domain": domain, "facts": {key: fact.transport() for key, fact in facts.items()},
                    "available_follow_ups": {key: option.label for key, option in options.items()}}
            if len(json.dumps(data, ensure_ascii=False).encode()) > MAX_INPUT_BYTES:
                raise ModelFailure("INPUT_TOO_LARGE")
            remaining = stop - time.monotonic()
            if remaining < .2:
                raise ModelFailure("DEADLINE")
            if calls >= MAX_CALLS or charge() != "CHARGED":
                raise ModelFailure("BUDGET")
            calls += 1
            remaining = stop - time.monotonic()
            if remaining <= 0:
                raise ModelFailure("DEADLINE")
            details = {"stage": stage, "round": calls, "format": self.provider.settings.api_format,
                       "factCount": len(facts), "candidateCount": len(options)}
            if audit and not audit("MODEL_STARTED", details):
                raise ModelFailure("DEADLINE")
            start = time.monotonic()
            try:
                output = asyncio.run(self.provider.request(data, remaining, repair))
                if not valid_decision(output, facts, options):
                    raise ModelFailure("UNSUPPORTED_DECISION", retry=True)
                routine = {"NORMAL", "CONSUMED", "BIZ_COMPLETE", "LOCAL_ONLY"}
                priority = {"CONFIRMED_INCONSISTENCY", "DATABASE_DOWN", "PUBLISH_EXHAUSTED", "CONSUMER_FAILURE"}
                if facts[output["focus"]].finding in routine and any(fact.finding in priority for fact in facts.values()):
                    raise ModelFailure("LOW_PRIORITY_DECISION", retry=True)
            except ModelFailure as failure:
                if audit:
                    audit("MODEL_FINISHED", {**details, "outcome": "FAILED", "reason": failure.reason,
                                             "elapsedMs": round((time.monotonic() - start) * 1000)})
                raise
            if audit:
                audit("MODEL_FINISHED", {**details, "outcome": "SUCCEEDED", "followUpSelected": output["followUp"] is not None,
                                         "elapsedMs": round((time.monotonic() - start) * 1000)})
            self.provider.success()
            return output

        try:
            facts, options = collect(domain, result, filters, allowed)
            if not facts:
                return degraded("INSUFFICIENT_EVIDENCE")
            try:
                decision = decide(facts, options)
            except ModelFailure as first:
                self.provider.fail(first)
                if not first.retry or time.monotonic() < self.provider.open_until:
                    return degraded(first.reason)
                decision = decide(facts, options, stage="REPAIR")
        except ModelFailure as failure:
            self.provider.fail(failure)
            return degraded(failure.reason)
        except Exception:
            return degraded("ASSIST_UNAVAILABLE")

        follow_up, supplemental, partial = decision["followUp"], None, None
        if follow_up:
            # The query has its own bounded Java timeout. Retain the task lease
            # and a persistence margin before issuing any supplemental request.
            if min(stop, deadline) - time.monotonic() < 5.1:
                partial = "FOLLOW_UP_DEADLINE"
            elif claim_follow_up and claim_follow_up() != "CHARGED":
                partial = "FOLLOW_UP_ALREADY_USED"
            else:
                try:
                    option = options[follow_up]
                    response = query(option.tool, option.filters)
                    supplemental = follow_up_fact(response, option)
                    if supplemental.finding == "TRACE_INCOMPLETE":
                        partial = "FOLLOW_UP_INCOMPLETE"
                    elif supplemental == facts[follow_up]:
                        partial = "NO_NEW_EVIDENCE"
                    elif calls < MAX_CALLS:
                        new_ref = f"E{len(facts)+1}"
                        facts[new_ref] = supplemental
                        try:
                            review_facts = {key: fact for key, fact in facts.items() if key != follow_up}
                            decision = decide(review_facts, {}, stage="REVIEW")
                        except ModelFailure as failure:
                            self.provider.fail(failure)
                            partial = "FOLLOW_UP_SUMMARY_UNAVAILABLE"
                        except Exception:
                            partial = "FOLLOW_UP_SUMMARY_UNAVAILABLE"
                except Exception:
                    partial = "FOLLOW_UP_UNAVAILABLE"

        focus = facts[decision["focus"]]
        if supplemental and supplemental.finding != "TRACE_INCOMPLETE" and focus == facts[follow_up]:
            focus = supplemental
        title, next_step = OBSERVATIONS[focus.finding]
        latest_verified = supplemental and supplemental.finding != "TRACE_INCOMPLETE"
        if latest_verified and focus in (facts[follow_up], supplemental):
            next_step = OBSERVATIONS[supplemental.finding][1]
        same_evidence = latest_verified and supplemental == facts[follow_up]
        report = {"status": "ENHANCED", "title": title, "nextStep": next_step, "calls": calls,
                  "evidence": [facts[key].display() for key in decision["evidence"]
                               if same_evidence or not latest_verified or facts[key] != supplemental]}
        if same_evidence:
            report["followUp"] = {"title": "与初次诊断一致", "evidence": "已重新核对本次任务的记录。"}
        elif supplemental:
            report["followUp"] = {"title": OBSERVATIONS[supplemental.finding][0], "evidence": supplemental.display()}
        if partial:
            report["reason"] = partial
        return report


def configured_assistant():
    if os.getenv("AGENT_MODEL_ENABLED", "0") != "1":
        return None
    if os.getenv("AGENT_MODEL_EGRESS_APPROVED") != "1":
        return ModelAssistant(reason="EGRESS_NOT_APPROVED")
    try:
        return ModelAssistant(ChatProvider(ProviderSettings.from_env()))
    except (ValueError, TypeError, OSError):
        return ModelAssistant(reason="CONFIGURATION")


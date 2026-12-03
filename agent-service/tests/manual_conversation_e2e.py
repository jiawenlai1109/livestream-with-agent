"""Opt-in isolated conversation check using existing local Java, Worker, database and Chromium fixtures."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import uuid

import httpx
from websockets.sync.client import connect

from deepseek_capture import Page, chromium
from manual_deepseek_e2e import Lab, create_task, login, task_state
from manual_e2e import await_value, port


ROOT = Path(__file__).resolve().parents[2]
TASKS = "/api/v1/ops/agent/tasks"
CONVERSATIONS = "/api/v1/ops/agent/conversations"
QUESTION = "用户已付款，为什么还没发放权益？"
FOLLOW_UP = "那刚才那笔现在到账了吗？"


class ConversationLab(Lab):
    def start(self, name, args, env, cwd=ROOT):
        return super().start(name, args, {**env, "AGENT_MODEL_ENABLED": "0"}, cwd)


def context(lab, task):
    response = httpx.get(
        f"{lab.java_url}/internal/agent/v1/tasks/{task}/context",
        headers={"Authorization": f"Bearer {lab.runtime_token}"}, timeout=5, trust_env=False,
    )
    response.raise_for_status()
    return response.json()


def turn_payload(prompt):
    return {"clientRequestId": uuid.uuid4().hex, "prompt": prompt}


def assert_api(lab, operator, owner, source_task, order_id):
    initial = operator.get(CONVERSATIONS, params={"taskId": source_task})
    initial.raise_for_status()
    assert initial.json()["conversation"] is None
    cookies = operator.cookies.get("LS_SESSION")
    origin = operator.headers["Origin"]

    def post(path, data):
        with httpx.Client(base_url=lab.java_url, timeout=10, trust_env=False,
                          cookies={"LS_SESSION": cookies}, headers={"Origin": origin}) as client:
            result = client.post(path, json=data)
            result.raise_for_status()
            return result.json()

    with ThreadPoolExecutor(max_workers=2) as workers:
        attached = list(workers.map(lambda _: post(CONVERSATIONS, {"taskId": source_task}), range(2)))
    assert attached[0]["conversationId"] == attached[1]["conversationId"]
    conversation = attached[0]
    conversation_url = CONVERSATIONS + "/" + conversation["conversationId"]
    assert conversation["anchorTaskId"] == source_task
    assert (conversation["orderKind"], conversation["orderId"]) == ("seckill", order_id)
    assert [turn["taskId"] for turn in conversation["turns"]] == [source_task]

    another_id = str(uuid.uuid4())
    seed = turn_payload("核对同一笔订单的发放状态")
    with ThreadPoolExecutor(max_workers=2) as workers:
        turns = list(workers.map(lambda _: post(conversation_url + "/turns", seed), range(2)))
    new_id = turns[0]["taskId"]
    assert new_id != source_task and new_id == turns[1]["taskId"]
    assert operator.post(conversation_url + "/turns", json={**seed, "prompt": "changed"}).status_code == 409
    assert operator.post(conversation_url + "/turns", json={**seed, "filters": {"orderId": another_id}}).status_code == 400

    original, fresh = context(lab, source_task), context(lab, new_id)
    assert original["grantId"] != fresh["grantId"]
    assert fresh["domain"] == "ORDER" and fresh["filters"] == {"kind": "seckill", "orderId": order_id}
    changed = operator.post(
        TASKS + "/" + new_id + "/input",
        json={"expectedVersion": fresh["version"], "filters": {"kind": "seckill", "orderId": another_id}},
    )
    assert changed.status_code == 409 and changed.json()["code"] == "CONVERSATION_SCOPE_LOCKED"
    with httpx.Client(base_url=lab.java_url, trust_env=False, timeout=5,
                      headers={"Authorization": f"Bearer {lab.runtime_token}"}) as runtime:
        swapped = runtime.post(f"/internal/agent/v1/tasks/{new_id}/queries/get_order_diagnostics", json={
            "grantId": fresh["grantId"], "filters": {"kind": "seckill", "orderId": another_id},
        })
        assert swapped.status_code == 403
        stale = runtime.post(f"/internal/agent/v1/tasks/{new_id}/queries/get_order_diagnostics", json={
            "grantId": original["grantId"], "filters": fresh["filters"],
        })
        assert stale.status_code == 403
    assert context(lab, new_id)["filters"] == {"kind": "seckill", "orderId": order_id}
    assert operator.get(CONVERSATIONS, params={"taskId": new_id}).json()["conversation"]["conversationId"] == conversation["conversationId"]
    assert operator.post(CONVERSATIONS, json={"taskId": new_id}).json()["conversationId"] == conversation["conversationId"]

    second_operator = "agpeer" + uuid.uuid4().hex[:12]
    with httpx.Client(base_url=lab.java_url, timeout=5, trust_env=False, headers={"Origin": origin}) as guest:
        registration = guest.post("/api/v1/auth/register", json={"username": second_operator, "password": lab.password})
        registration.raise_for_status()
    lab.sql("update accounts set role_name='OPERATOR' where username=%s", (second_operator,))
    peer, peer_id = login(lab.java_url, lab.web_url, second_operator, lab.password)
    with closing(peer):
        assert peer_id != owner
        assert peer.get(conversation_url).status_code == 404
        assert peer.get(CONVERSATIONS, params={"taskId": source_task}).status_code == 404
        assert peer.post(conversation_url + "/turns", json=turn_payload("继续查")).status_code == 404
        assert peer.post(CONVERSATIONS, json={"taskId": source_task}).status_code == 404

    system_task = create_task(operator, "SYS", {}, "系统健康情况")
    assert operator.post(CONVERSATIONS, json={"taskId": system_task}).status_code == 400
    mixed_task = create_task(operator, "AUTO", {"domains": [
        {"domain": "ORDER", "filters": {"kind": "seckill", "orderId": order_id}},
        {"domain": "SYS", "filters": {}},
    ]}, "订单和系统联查")
    mixed = operator.post(CONVERSATIONS, json={"taskId": mixed_task})
    mixed.raise_for_status()
    assert mixed.json()["orderId"] == order_id
    assert [turn["taskId"] for turn in operator.get(conversation_url).json()["turns"]] == [source_task, new_id]
    task_state(operator, new_id)
    return conversation_url


def assert_browser(lab, operator, output, source_task, conversation_url, order_id, recharge_id, profile_path):
    debug = port()
    lab.start("browser", [
        str(chromium()), "--headless=new", "--disable-background-networking", "--disable-sync",
        "--no-first-run", "--no-default-browser-check", "--remote-debugging-address=127.0.0.1",
        f"--remote-debugging-port={debug}", f"--user-data-dir={profile_path}", "about:blank",
    ], {})
    with httpx.Client(trust_env=False, timeout=3) as probe:
        await_value("Vite", lambda: probe.get(lab.web_url).status_code == 200, 25)
        ws_url = await_value("Chromium", lambda: next((tab["webSocketDebuggerUrl"] for tab in
            probe.get(f"http://127.0.0.1:{debug}/json/list").json() if tab["type"] == "page"), None), 20)
    with connect(ws_url, proxy=None, max_size=20 * 1024 * 1024, open_timeout=10) as ws:
        page = Page(ws)
        page.call("Page.enable")
        page.call("Emulation.setDeviceMetricsOverride", width=1440, height=1050, deviceScaleFactor=1, mobile=False)
        page.goto(lab.web_url)
        page.wait("!!document.querySelector('#username')")
        login_body = json.dumps({"username": lab.operator, "password": lab.password})
        assert page.js(f"""fetch('/api/v1/auth/login',{{method:'POST',headers:{{'Content-Type':'application/json'}},body:JSON.stringify({login_body})}}).then(x=>x.status)""") == 200

        def reload_and_open():
            time_origin = page.js("performance.timeOrigin")
            page.call("Page.reload")

            def new_workbench():
                try:
                    return page.js(f"""(() => {{
                      const panel = document.querySelector('.agent-panel');
                      if (performance.timeOrigin === {json.dumps(time_origin)} || !panel) return false;
                      panel.open = true;
                      return true;
                    }})()""")
                except RuntimeError:
                    return False

            await_value("reloaded workbench", new_workbench, 35)

        def choose_task(question):
            button = f"[...document.querySelectorAll('.agent-panel li button')].find(b=>b.textContent.includes({json.dumps(question)}))"
            page.wait(f"!!{button}")
            page.js(button + ".click()")

        reload_and_open()
        choose_task(QUESTION)
        page.wait("document.querySelector('.agent-result')?.innerText.includes('订单会话')")
        page.wait(f"document.querySelector('.agent-result')?.innerText.includes({json.dumps(order_id)})")
        page.wait("!!document.querySelector('.conversation-form textarea')")

        # Change only the disposable fixture. The second report must refresh, the first remains historical.
        lab.sql("""insert into seckill_entitlements(id,order_id,campaign_id,user_id,entitlement_name,created_at)
                   select %s,id,campaign_id,user_id,entitlement_name,UTC_TIMESTAMP(6) from seckill_orders where id=%s""",
                (str(uuid.uuid4()), order_id))
        page.js(f"""(() => {{
          const label = [...document.querySelectorAll('.agent-result label')].find(e=>e.textContent.includes('追问内容'));
          const field = label?.querySelector('textarea') || (label?.htmlFor && document.getElementById(label.htmlFor))
            || [...document.querySelectorAll('.agent-result textarea')].find(e=>e.closest('form'));
          field.value={json.dumps(FOLLOW_UP)}; field.dispatchEvent(new Event('input',{{bubbles:true}}));

        }})()""")

        submit = "[...document.querySelectorAll('.agent-result button')].find(b=>b.textContent.includes('发送追问') && !b.disabled)"
        page.wait(f"!!{submit}")
        page.js(submit + ".click()")

        def last_turn():
            response = operator.get(conversation_url)
            response.raise_for_status()
            return next((turn for turn in response.json()["turns"] if turn["prompt"] == FOLLOW_UP), None)

        follow_up = await_value("persisted browser turn", last_turn)
        latest = task_state(operator, follow_up["taskId"])
        assert latest["result"]["evidence"][0]["data"]["entitlement"]
        assert follow_up["taskId"] != source_task
        assert not task_state(operator, source_task)["result"]["evidence"][0]["data"]["entitlement"]
        page.wait(f"document.querySelector('.agent-result__question')?.innerText.includes({json.dumps(FOLLOW_UP)})")
        page.wait("document.querySelector('[data-agent-domain=ORDER]')?.innerText.includes('已生成')")
        page.screenshot(output / "order-conversation-follow-up.png", ".agent-result")

        reload_and_open()
        choose_task(FOLLOW_UP)
        page.wait("document.querySelector('.agent-result')?.innerText.includes('订单会话')")
        page.wait(f"document.querySelector('.agent-result')?.innerText.includes({json.dumps(QUESTION)})")
        button = f"[...document.querySelectorAll('.agent-result button')].find(b=>b.textContent.includes('查看报告') && b.parentElement.innerText.includes({json.dumps(QUESTION)}))"
        page.wait(f"!!{button}")
        page.js(button + ".click()")
        page.wait(f"document.querySelector('.agent-result__question')?.innerText.includes({json.dumps(QUESTION)})")
        page.wait("document.querySelector('[data-agent-domain=ORDER]')?.innerText.includes('未查到')")
        separate_question = "从工作台开启另一笔充值订单会话"
        separate_task = create_task(operator, "ORDER", {"kind": "recharge", "orderId": recharge_id}, separate_question)
        page.js("[...document.querySelectorAll('.agent-panel button')].find(b=>b.textContent.trim()==='刷新列表').click()")
        choose_task(separate_question)
        start = "[...document.querySelectorAll('.agent-result button')].find(b=>b.textContent.trim()==='继续追问')"
        page.wait(f"!!{start}")
        page.js(start + ".click()")
        page.wait("document.querySelector('.agent-result')?.innerText.includes('订单会话')")
        page.wait("!!document.querySelector('.conversation-form textarea')")
        attached = operator.get(CONVERSATIONS, params={"taskId": separate_task}).json()["conversation"]
        assert attached["orderId"] == recharge_id and attached["orderKind"] == "recharge"
        assert lab.sql("select count(*) from agent_actions") == ((0,),)
        try:
            page.call("Browser.close")
        except Exception:
            pass


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("jar", type=Path)
    parser.add_argument("java", type=Path)
    parser.add_argument("--api-only", action="store_true")
    args = parser.parse_args()
    output = ROOT / ".local" / "agent-conversation" / ("run-" + uuid.uuid4().hex[:8])
    output.mkdir(parents=True)
    print("Evidence:", output, flush=True)
    with TemporaryDirectory(prefix="livestream-conversation-browser-") as profile, ConversationLab(output) as lab:
        lab.boot(args.jar.resolve(strict=True), args.java.resolve(strict=True))
        operator, owner = login(lab.java_url, lab.web_url, lab.operator, lab.password)
        with closing(operator):
            order, _, _, recharge, *_ = lab.fixtures(owner)
            source_task = create_task(operator, "ORDER", {"kind": "seckill", "orderId": order}, QUESTION)
            first = task_state(operator, source_task)
            assert not first["result"]["evidence"][0]["data"]["entitlement"]
            conversation_url = assert_api(lab, operator, owner, source_task, order)
            print("PASS concurrent attachment and turns, scoped grants and queries, owner isolation, mixed anchor", flush=True)
            if not args.api_only:
                assert_browser(lab, operator, output, source_task, conversation_url, order, recharge, profile)
                print("PASS browser follow-up, fresh entitlement evidence, history survives reload, no action created", flush=True)


if __name__ == "__main__":
    main()


"""Capture the running Vue workbench and a separate evidence view via local Chromium."""
import base64
from html import escape
import json
from pathlib import Path
import time

import httpx
from websockets.sync.client import connect

from manual_e2e import await_value, port


class Page:
    def __init__(self, websocket):
        self.websocket = websocket
        self.number = 0

    def call(self, method, **params):
        self.number += 1
        self.websocket.send(json.dumps({"id":self.number, "method":method, "params":params}))
        while True:
            message = json.loads(self.websocket.recv(timeout=20))
            if message.get("id") == self.number:
                if "error" in message:
                    raise RuntimeError(f"Browser {method} failed")
                return message.get("result", {})

    def js(self, script):
        value = self.call("Runtime.evaluate", expression=script, returnByValue=True, awaitPromise=True)
        if "exceptionDetails" in value:
            raise RuntimeError("Browser page evaluation failed")
        return value["result"].get("value")

    def wait(self, expression):
        return await_value("workbench visible state", lambda: self.js(expression), 35)

    def goto(self, url):
        self.call("Page.navigate", url=url)

    def screenshot(self, path, selector=None):
        options = {"format":"png","captureBeyondViewport":True}
        if selector:
            options["clip"] = self.js(
                f"""(() => {{
                  const r = document.querySelector({json.dumps(selector)}).getBoundingClientRect();
                  return {{x:Math.max(0,r.x+scrollX-16), y:Math.max(0,r.y+scrollY-12),
                           width:Math.min(1400, Math.ceil(r.width)+32), height:Math.ceil(r.height)+24, scale:1}};
                }})()"""
            )
        path.write_bytes(base64.b64decode(self.call("Page.captureScreenshot", **options)["data"]))


def chromium():
    candidates = (
        Path("C:/Program Files/Google/Chrome/Application/chrome.exe"),
        Path("C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe"),
        Path("C:/Program Files/Microsoft/Edge/Application/msedge.exe"),
    )
    return next((candidate for candidate in candidates if candidate.is_file()), None)


def safe(value):
    return escape(str(value))


def model_page(title, cases):
    cards = []
    for case in cases:
        analysis = case["deepseek"]
        answer = analysis.get("output") or {}
        facts = case["facts"]
        article = f"""
        <article>
        <div class="meta">{safe(case["domain"])} · {safe(case["status"])} ·
        {safe(analysis["state"])} · {safe(analysis.get("elapsed_ms","—"))} ms</div>
        <h2>{safe(case["scenario"])}</h2>
        <p class="question">{safe(case["question"])}</p>
        <p class="answer">{safe(answer.get("summary","本场景无可用模型输出。"))}</p>
        <p class="cites">{safe(answer.get("verdict","—"))} · {safe(" · ".join(answer.get("citations", [])))}</p>
        <div class="tags">{''.join(f'<span class="{"ok" if ok else "fail"}">{safe({"valid_json":"JSON","classification":"分类","required_evidence":"证据","approval_policy":"审批"}[check])} {"通过" if ok else "待核对"}</span>' for check,ok in case["checks"].items())}</div>
        </article>"""
        cards.append(article)
    return f"""<!doctype html><html lang="zh-CN"><meta charset="utf-8">
    <style>
    :root {{ font-family: "Microsoft YaHei UI", system-ui, sans-serif; color:#172846; background:#eaf0f8 }}
    body {{ margin:0; }} main {{ padding:32px; max-width:1320px; margin:auto; }}
    header {{ border-bottom:1px solid #cdd8e8; padding:4px 2px 20px; margin-bottom:20px; }}
    h1 {{ font-size:33px; margin:10px 0; }} p {{ line-height:1.65; margin:8px 0; }}
    .grid {{ display:grid; grid-template-columns:1fr 1fr; gap:14px; }}
    article {{ background:#fff; border:1px solid #ccd8e8; border-radius:12px; padding:15px 18px; }}
    h2 {{ font-size:22px; margin:6px 0; }} .meta,.question,.cites {{ color:#495d7c; font-size:14px; }}
    .answer {{ font-size:16px; }} .cites {{ overflow-wrap:anywhere; }}
    .tags {{ display:flex; gap:7px; flex-wrap:wrap; }}
    .tags span {{ border-radius:6px; padding:3px 7px; font-size:12px; }}
    .ok {{ color:#18543e; background:#e6f5ec; }} .fail {{ color:#943813; background:#fff0df; }}
    </style><main id="evidence"><header><div>LiveStream · 隔离验收报告</div>
    <h1>{safe(title)}</h1><p>DeepSeek Flash 真实接口响应 · 合成业务数据 · 只读证据</p></header>
    <div class="grid">{''.join(cards)}</div></main></html>"""


def capture(lab, out, cases, waiting, order, client):
    browser = chromium()
    if browser is None:
        raise RuntimeError("Local Chrome or Edge was not installed")
    with httpx.Client(trust_env=False, timeout=3) as local:
        await_value("Vite workbench", lambda: local.get(lab.web_url).status_code == 200, 20)
        debugging_port = port()
        lab.start("browser", [str(browser), "--headless=new", "--disable-background-networking",
                              "--disable-sync", "--disable-extensions", "--no-first-run", "--no-default-browser-check",
                              "--remote-debugging-address=127.0.0.1", f"--remote-debugging-port={debugging_port}",
                              f"--user-data-dir={out / 'chrome-profile'}", "about:blank"], {})
        ws = await_value("Chromium DevTools", lambda: next((x["webSocketDebuggerUrl"]
                         for x in local.get(f"http://127.0.0.1:{debugging_port}/json/list").json()
                         if x["type"] == "page"), None), 20)
    shots = []
    with connect(ws, proxy=None, max_size=20 * 1024 * 1024, open_timeout=10) as connection:
        page = Page(connection)
        page.call("Page.enable")
        page.call("Emulation.setDeviceMetricsOverride", width=1440, height=1050, deviceScaleFactor=1, mobile=False)
        page.goto(lab.web_url)
        page.wait("document.readyState === 'complete' && !!document.querySelector('#username')")
        login_body = json.dumps({"username":lab.operator,"password":lab.password})
        status = page.js(f"""fetch('/api/v1/auth/login',{{method:'POST', headers:{{'Content-Type':'application/json'}},
                         body:JSON.stringify({login_body})}}).then(response=>response.status)""")
        assert status == 200, "browser fixture login failed"
        page.call("Page.reload")
        page.wait("!!document.querySelector('.agent-panel')")
        page.js("document.querySelector('.agent-panel').open = true")
        wait_id = json.dumps(waiting)
        cross_name = json.dumps("订单与消息跨域")
        page.wait(f"[...document.querySelectorAll('.agent-panel li button')].some(x=>x.textContent.includes({cross_name}))")
        page.js(f"[...document.querySelectorAll('.agent-panel li button')].find(x=>x.textContent.includes({cross_name})).click()")
        page.wait("document.querySelectorAll('.agent-report').length === 2")
        page.js("document.querySelector('.agent-report').parentElement.scrollIntoView()")
        path = out / "01-workbench-cross-domain.png"
        # Capture both domain reports together, with the real task heading.
        page.screenshot(path, ".agent-result")
        shots.append(path.name)

        page.js("[...document.querySelectorAll('.agent-panel li button')].find(x=>x.textContent.includes('缺少领域和过滤条件')).click()")
        page.wait("!![...document.querySelectorAll('.agent-panel button')].find(x=>x.textContent.includes('提交补充条件'))")
        path = out / "02-workbench-waiting-input.png"
        page.screenshot(path, ".agent-result")
        shots.append(path.name)
        amendment = json.dumps(json.dumps({"kind":"seckill","orderId":order}))
        page.js(f"""(() => {{
          const button = [...document.querySelectorAll('.agent-panel button')].find(x=>x.textContent.includes('提交补充条件'));
          const parent = button.parentElement;
          const domain = parent.querySelector('select');
          if (domain) {{ domain.value='ORDER'; domain.dispatchEvent(new Event('change',{{bubbles:true}})); }}
          const text = parent.querySelector('textarea');
          text.value={amendment}; text.dispatchEvent(new Event('input',{{bubbles:true}}));
          button.click();
        }})()""")
        from manual_deepseek_e2e import task_state
        task_state(client, waiting, {"SUCCEEDED", "PARTIAL"})
        page.wait("!![...document.querySelectorAll('.agent-panel button')].find(x=>x.textContent.includes('刷新详情'))")
        page.js("[...document.querySelectorAll('.agent-panel button')].find(x=>x.textContent.includes('刷新详情')).click()")
        page.wait(f"document.querySelector('.agent-panel').textContent.includes({wait_id}) && ['SUCCEEDED','PARTIAL'].includes(document.querySelector('.agent-status')?.dataset.status) && !!document.querySelector('[data-agent-domain=ORDER]')")
        path = out / "03-workbench-resumed.png"
        page.screenshot(path, ".agent-result")
        shots.append(path.name)

        groups = (
            ("04-deepseek-operations.png","经营指标与订单异常", [cases[i] for i in (0,1,2,3,4,12)]),
            ("05-deepseek-system-mq.png","系统、消息与等待审批", [cases[i] for i in (5,6,7,8,9)]),
            ("06-deepseek-cross-domain.png","跨域协作后的模型解读", [cases[i] for i in (10,11)]),
        )
        for filename, title, selected in groups:
            encoded = base64.b64encode(model_page(title, selected).encode()).decode()
            page.goto("data:text/html;base64," + encoded)
            expected = json.dumps(title)
            page.wait(f"document.querySelector('#evidence h1')?.textContent === {expected}")
            path = out / filename
            page.screenshot(path, "#evidence")
            shots.append(path.name)
    return shots


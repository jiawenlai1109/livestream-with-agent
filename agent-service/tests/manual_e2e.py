"""Opt-in full HTTP/RabbitMQ/PG/MySQL smoke test using only disposable databases.

Set AGENT_E2E_MYSQL_JDBC, AGENT_E2E_PG_DSN, AGENT_E2E_AMQP_URL,
AGENT_E2E_JAVA and AGENT_E2E_JAR. Never point this script at existing data.
The Java seed creates synthetic accounts; the script does not delete DB data.
"""
import json
import os
import socket
import subprocess
import sys
import time
import uuid
from pathlib import Path

import httpx


def seed_g2(jdbc_url, user, password, owner):
    """One synthetic PAID order and one DEAD original event, never a real order."""
    from urllib.parse import urlsplit
    import pymysql
    address=urlsplit(jdbc_url.removeprefix('jdbc:'))
    if address.hostname not in ('127.0.0.1','localhost') or address.path != '/agent_e2e':
        raise RuntimeError('G2 fixture requires loopback disposable agent_e2e schema')
    order, event, campaign, reservation=(str(uuid.uuid4()) for _ in range(4))
    payload=json.dumps({'orderId':order,'campaignId':campaign,'reservationId':reservation,'userId':owner,'entitlementName':'synthetic'})
    conn=pymysql.connect(host=address.hostname,port=address.port or 3306,user=user,password=password,database='agent_e2e')
    try:
        with conn.cursor() as cur:
            cur.execute("insert into seckill_orders(id,reservation_id,campaign_id,user_id,amount_fen,currency,entitlement_name,status,created_at,pay_by,ends_at) values(%s,%s,%s,%s,100,'CNY','synthetic','PAID',UTC_TIMESTAMP(6)-interval 10 minute,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",(order,reservation,campaign,owner))
            cur.execute("insert into payment_notifications(notification_id,provider_payment_id,order_id,amount_fen,currency,result,outcome,created_at) values(%s,%s,%s,100,'CNY','SUCCEEDED','OK',UTC_TIMESTAMP(6)-interval 10 minute)",(str(uuid.uuid4()),str(uuid.uuid4()),order))
            cur.execute("insert into outbox_events(event_id,event_type,event_version,aggregate_id,occurred_at,payload_json,status,attempts,next_attempt_at) values(%s,'seckill.entitlement.requested',1,%s,UTC_TIMESTAMP(6)-interval 10 minute,%s,'DEAD',8,UTC_TIMESTAMP(6))",(event,order,payload))
        conn.commit()
    finally:conn.close()
    return order,event


def assert_g2_unchanged(jdbc_url,user,password,order,event):
    from urllib.parse import urlsplit
    import pymysql
    address=urlsplit(jdbc_url.removeprefix('jdbc:'))
    conn=pymysql.connect(host=address.hostname,port=address.port or 3306,user=user,password=password,database='agent_e2e')
    try:
        with conn.cursor() as cur:
            cur.execute('select status,attempts from outbox_events where event_id=%s',(event,));assert cur.fetchone()==('DEAD',8)
            cur.execute('select status from seckill_orders where id=%s',(order,));assert cur.fetchone()==('PAID',)
            cur.execute('select count(*) from seckill_entitlements where order_id=%s',(order,));assert cur.fetchone()==(0,)
    finally:conn.close()


def port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def await_value(description, fn, seconds=75):
    deadline = time.monotonic() + seconds
    last = None
    while time.monotonic() < deadline:
        try:
            last = fn()
            if last:
                return last
        except (httpx.HTTPError, OSError):
            pass
        time.sleep(.5)
    raise AssertionError(f"{description} timed out: {last!r}")


def main():
    if os.environ.get('AGENT_E2E_DISPOSABLE') != 'YES':
        raise RuntimeError('Explicit disposable database acknowledgement is required')
    needed = ('AGENT_E2E_MYSQL_JDBC', 'AGENT_E2E_DB_USER', 'AGENT_E2E_DB_PASSWORD',
              'AGENT_E2E_PG_DSN', 'AGENT_E2E_AMQP_URL', 'AGENT_E2E_JAVA', 'AGENT_E2E_JAR')
    missing = [k for k in needed if not os.environ.get(k)]
    if missing:
        raise RuntimeError('Missing ' + ','.join(missing))
    root = Path(__file__).resolve().parents[2]
    g2=os.environ.get('AGENT_E2E_G2')=='YES'
    logs = root / '.local' / ('agent-p22-p30' if g2 else 'agent-p10-p21') / ('e2e-' + uuid.uuid4().hex[:8])
    logs.mkdir(parents=True)
    java_port, py_port = port(), port()
    java_url, py_url = f'http://127.0.0.1:{java_port}', f'http://127.0.0.1:{py_port}'
    jt, pt = uuid.uuid4().hex, uuid.uuid4().hex
    username = 'agop' + uuid.uuid4().hex[:10]
    host = 'aghost' + uuid.uuid4().hex[:10]
    password = uuid.uuid4().hex
    from urllib.parse import urlsplit, unquote
    rabbit = urlsplit(os.environ['AGENT_E2E_AMQP_URL'])
    queue_telemetry=g2 and os.environ.get('AGENT_E2E_QUEUE_TELEMETRY')=='YES'
    if queue_telemetry:
        if rabbit.hostname not in ('127.0.0.1','localhost'):
            raise RuntimeError('Queue fixtures require the disposable loopback broker')
        import pika
        connection=pika.BlockingConnection(pika.URLParameters(os.environ['AGENT_E2E_AMQP_URL']))
        try:
            channel=connection.channel()
            # Fixture-only queues in the disposable broker, no business messages.
            for queue in ('livestream.m2','livestream.m2.failed'):channel.queue_declare(queue=queue,durable=True)
        finally:connection.close()
    env = dict(os.environ, PYTHONPATH=str(root/'agent-service'),
               AGENT_PG_DSN=os.environ['AGENT_E2E_PG_DSN'], AGENT_AMQP_URL=os.environ['AGENT_E2E_AMQP_URL'],
               AGENT_JAVA_BASE=java_url, AGENT_RUNTIME_JAVA_TOKEN=jt, AGENT_RUNTIME_API_TOKEN=pt,
               AGENT_DECLARE_TOPOLOGY='1', LS_SEED_ENABLED='true', LS_SEED_HOST_USERNAME=host,
               LS_SEED_HOST_PASSWORD=password, LS_SEED_OPERATOR_USERNAME=username, LS_SEED_OPERATOR_PASSWORD=password,
               LS_DB_URL=os.environ['AGENT_E2E_MYSQL_JDBC'], LS_DB_USER=os.environ['AGENT_E2E_DB_USER'],
               LS_DB_PASSWORD=os.environ['AGENT_E2E_DB_PASSWORD'], LS_ORIGIN=java_url, LS_COOKIE_SECURE='false',
               SPRING_RABBITMQ_HOST=rabbit.hostname, SPRING_RABBITMQ_PORT=str(rabbit.port),
               SPRING_RABBITMQ_USERNAME=unquote(rabbit.username), SPRING_RABBITMQ_PASSWORD=unquote(rabbit.password),
               LS_AGENT_RUNTIME_TOKEN=jt, LS_AGENT_RUNTIME_BASE_URL=py_url, LS_AGENT_RUNTIME_API_TOKEN=pt,
               LS_AGENT_ENABLED='true', LS_AGENT_MESSAGING_ENABLED='true')
    procs, handles = [], []
    def start(name, args):
        handle = (logs / (name + '.log')).open('w', encoding='utf-8')
        handles.append(handle)
        proc = subprocess.Popen(args, cwd=root, env=env, stdout=handle, stderr=subprocess.STDOUT,
                                creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
        procs.append(proc)
        return proc
    try:
        start('python-api', [sys.executable, '-m', 'uvicorn', 'agent_runtime.api:app_factory', '--factory', '--host','127.0.0.1','--port',str(py_port)])
        start('java', [env['AGENT_E2E_JAVA'], '-jar', env['AGENT_E2E_JAR'], '--server.address=127.0.0.1', f'--server.port={java_port}',
                       '--ls.agent.enabled=true', '--ls.agent.messaging.enabled=true', '--ls.messaging.enabled=false', f'--ls.agent.queue-telemetry.enabled={str(queue_telemetry).lower()}'])
        with httpx.Client(base_url=java_url, timeout=5, headers={'Origin':java_url}) as browser:
            await_value('Java readiness', lambda: browser.get('/api/v1/health/ready').status_code == 200)
            # Readiness only checks the database; ApplicationRunner may still
            # be initializing the synthetic accounts. Retry only bounded 401s.
            for attempt in range(4):
                login=browser.post('/api/v1/auth/login',json={'username':username,'password':password})
                if login.status_code != 401:break
                time.sleep(.75)
            login.raise_for_status()
            if g2:
                synthetic_order,synthetic_event=seed_g2(env['LS_DB_URL'],env['LS_DB_USER'],env['LS_DB_PASSWORD'],login.json()['userId'])
            start('consumer', [sys.executable,'-m','agent_runtime.consumer'])
            start('worker', [sys.executable,'-m','agent_runtime.worker'])
            cases = [('BIZ', {'from':'2026-11-24T00:00:00Z','to':'2026-12-01T00:00:00Z'}, 'BIZ'),
                     ('ORDER', {'kind':'seckill','orderId':'synthetic-absent'}, 'ORDER'),
                     ('AUTO', {'from':'2026-11-24T00:00:00Z','to':'2026-12-01T00:00:00Z'}, 'BIZ'),
                     ('AUTO', {}, None)]
            if g2:
                cases.extend([('SYS',{},'SYS'),('MQ',{'eventId':synthetic_event},'MQ'),
                              ('AUTO',{'domains':[{'domain':'ORDER','filters':{'kind':'seckill','orderId':synthetic_order}},{'domain':'MQ','filters':{'eventId':synthetic_event}}]},'MULTI'),
                              ('AUTO',{'domains':[{'domain':'BIZ','filters':{'from':'2026-11-24T00:00:00Z','to':'2026-12-01T00:00:00Z'}},{'domain':'SYS','filters':{}},{'domain':'MQ','filters':{'eventId':synthetic_event}}]},'MULTI')])
            evidence = []
            for domain, filters, chosen in cases:
                body = {'clientRequestId':uuid.uuid4().hex,'prompt':'synthetic smoke '+domain,'domain':domain,'filters':filters}
                response = browser.post('/api/v1/ops/agent/tasks', json=body)
                assert response.status_code == 202, response.text
                task = response.json()['taskId']
                assert 'grantId' not in response.json()
                duplicate = browser.post('/api/v1/ops/agent/tasks', json=body)
                assert duplicate.status_code == 202 and duplicate.json()['taskId'] == task
                changed = browser.post('/api/v1/ops/agent/tasks', json=dict(body,prompt='changed'))
                assert changed.status_code == 409
                context_url = java_url+'/internal/agent/v1/tasks/'+task+'/context'
                assert httpx.get(context_url).status_code == 401
                context = httpx.get(context_url, headers={'Authorization':'Bearer '+jt})
                context.raise_for_status()
                if domain != 'AUTO':
                    other_tool = 'get_order_diagnostics' if domain == 'BIZ' else 'get_business_metrics'
                    denied = httpx.post(java_url+'/internal/agent/v1/tasks/'+task+'/queries/'+other_tool,
                                       headers={'Authorization':'Bearer '+jt},
                                       json={'grantId':context.json()['grantId'],'filters':{}})
                    assert denied.status_code == 403, denied.text
                elif g2 and chosen=='MULTI':
                    requested={entry['domain'] for entry in filters['domains']}
                    assert ('get_business_metrics' in context.json()['allowedTools'])==('BIZ' in requested)
                    assert ('get_order_diagnostics' in context.json()['allowedTools'])==('ORDER' in requested)
                    assert ('get_system_snapshot' in context.json()['allowedTools'])==('SYS' in requested)
                    assert ('get_event_trace' in context.json()['allowedTools'])==('MQ' in requested)
                def result():
                    res = browser.get('/api/v1/ops/agent/tasks/'+task); res.raise_for_status()
                    runtime = res.json().get('runtime', {})
                    state = runtime.get('task', {})
                    return state if state.get('status') in {'SUCCEEDED','PARTIAL','NEEDS_MANUAL','FAILED','WAITING_INPUT'} else None
                state = await_value('runtime result', result)
                if chosen is None:
                    assert state['status'] == 'WAITING_INPUT', state
                else:
                    assert state['status'] in {'SUCCEEDED','PARTIAL'}, state
                    assert state['result']['evidence'] is not None, state
                trace = browser.get('/api/v1/ops/agent/tasks/'+task+'/events') if g2 else httpx.get(py_url+'/internal/runtime/v1/tasks/'+task+'/events',headers={'Authorization':'Bearer '+pt})
                trace.raise_for_status()
                if g2:assert trace.json()['available'] is True
                events = trace.json()['items']
                routed = [e for e in events if e['kind']=='ROUTED']
                assert routed and routed[-1]['details']['domain'] == chosen, events
                assert any(e['kind']=='DOMAIN_COMPLETED' for e in events) == (chosen is not None), events
                if g2 and chosen=='MULTI':
                    assert set(state['result']['reports'])==requested,state
                    started={e['details']['domain'] for e in events if e['kind']=='DOMAIN_STARTED'}
                    assert started==requested,events
                if g2 and (domain=='MQ' or (chosen=='MULTI' and 'MQ' in requested)):
                    report=state['result'] if domain=='MQ' else state['result']['reports']['MQ']
                    suggestions=report['suggestions'];assert len(suggestions)==1 and suggestions[0]['eventId']==synthetic_event and len(suggestions[0]['previewFingerprint'])==64,report
                    telemetry=report['metrics']['queue_telemetry']['items'][0]
                    assert telemetry['available']==queue_telemetry,telemetry
                    if queue_telemetry:
                        assert {q['queue'] for q in telemetry['queues']}=={'livestream.m2','livestream.m2.failed'}
                        assert all(q['ready_messages']==0 and q['consumers']==0 for q in telemetry['queues']),telemetry
                evidence.append({'domain':domain, 'chosenDomain':chosen,'taskId':task,'status':state['status'],'result':state['result'],'trace':events})
                if g2 and chosen is None:
                    grant=context.json()['grantId']
                    amend=browser.post('/api/v1/ops/agent/tasks/'+task+'/input',json={'expectedVersion':1,'domain':'ORDER','filters':{'kind':'seckill','orderId':synthetic_order}})
                    assert amend.status_code==200,amend.text
                    resumed=browser.post('/api/v1/ops/agent/tasks',json=body)
                    assert resumed.status_code==202 and resumed.json()['taskId']==task
                    new_context=httpx.get(context_url,headers={'Authorization':'Bearer '+jt}).json()
                    assert new_context['grantId']!=grant and new_context['domain']=='ORDER'
                    old=httpx.post(java_url+'/internal/agent/v1/tasks/'+task+'/queries/get_order_diagnostics',headers={'Authorization':'Bearer '+jt},json={'grantId':grant,'filters':{}})
                    assert old.status_code==403
                    updated=await_value('amended task result',lambda: (s if (s:=result()) and s['status'] in {'SUCCEEDED','PARTIAL'} else None))
                    evidence.append({'domain':'INPUT','chosenDomain':'ORDER','taskId':task,'status':updated['status'],'result':updated['result'],'trace':browser.get('/api/v1/ops/agent/tasks/'+task+'/events').json()['items']})
            if g2:
                cancellation=browser.post('/api/v1/ops/agent/tasks',json={'clientRequestId':uuid.uuid4().hex,'prompt':'synthetic cancel','domain':'AUTO','filters':{}})
                assert cancellation.status_code==202
                cancel_id=cancellation.json()['taskId']
                cancelled=browser.post('/api/v1/ops/agent/tasks/'+cancel_id+'/cancel',json={'expectedVersion':1})
                assert cancelled.status_code==200 and cancelled.json()['status']=='CANCELLED'
                def cancel_status():
                    r=browser.get('/api/v1/ops/agent/tasks/'+cancel_id).json()
                    task=r.get('runtime',{}).get('task',{})
                    return task if task.get('status')=='CANCELLED' else None
                await_value('cancelled runtime',cancel_status)
                evidence.append({'domain':'CONTROL','chosenDomain':None,'taskId':cancel_id,'status':'CANCELLED','result':{},'trace':browser.get('/api/v1/ops/agent/tasks/'+cancel_id+'/events').json()['items']})
                assert_g2_unchanged(env['LS_DB_URL'],env['LS_DB_USER'],env['LS_DB_PASSWORD'],synthetic_order,synthetic_event)
            # Execution is reserved for P40; no runtime action endpoint is installed.
            blocked = httpx.post(java_url+'/internal/agent/v1/actions/synthetic/execute',headers={'Authorization':'Bearer '+jt})
            assert blocked.status_code == 404, (blocked.status_code, blocked.text)
            with httpx.Client(base_url=java_url, timeout=5, headers={'Origin':java_url}) as host_browser:
                host_login=host_browser.post('/api/v1/auth/login',json={'username':host,'password':password})
                host_login.raise_for_status()
                assert host_browser.get('/api/v1/ops/agent/tasks').status_code == 403
            (logs/'result.json').write_text(json.dumps({'status':'PASS','cases':evidence},ensure_ascii=False,indent=2),encoding='utf-8')
            print(json.dumps({'status':'PASS','cases':evidence,'logs':str(logs)},ensure_ascii=False,indent=2))
    finally:
        for proc in reversed(procs):
            if proc.poll() is None:
                proc.terminate()
        for proc in reversed(procs):
            try:
                proc.wait(timeout=8)
            except subprocess.TimeoutExpired:
                proc.kill(); proc.wait(timeout=5)
        for handle in handles:
            handle.close()
        print('Stopped all test processes. Logs:',logs)


if __name__ == '__main__':
    main()

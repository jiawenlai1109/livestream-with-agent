"""Parent-side G3 smoke test. Only isolated loopback DBs and synthetic fixtures.

Use the same AGENT_E2E_* environment variables as manual_e2e.py and explicitly
set AGENT_E2E_DISPOSABLE=YES. No pre-existing business database is accepted.
"""
import json
import os
import subprocess
import sys
import time
import uuid
from pathlib import Path
from urllib.parse import unquote, urlsplit

import httpx
import pymysql

from manual_e2e import await_value, port


def main():
    if os.getenv('AGENT_E2E_DISPOSABLE') != 'YES':
        raise RuntimeError('Explicit disposable environment acknowledgement required')
    keys=('AGENT_E2E_MYSQL_JDBC','AGENT_E2E_DB_USER','AGENT_E2E_DB_PASSWORD','AGENT_E2E_PG_DSN','AGENT_E2E_AMQP_URL','AGENT_E2E_JAVA','AGENT_E2E_JAR')
    if any(not os.getenv(k) for k in keys):raise RuntimeError('Missing isolated test environment variables')
    jdbc=os.environ['AGENT_E2E_MYSQL_JDBC']; mysql=urlsplit(jdbc.removeprefix('jdbc:'))
    pg=urlsplit(os.environ['AGENT_E2E_PG_DSN']); rabbit=urlsplit(os.environ['AGENT_E2E_AMQP_URL'])
    if mysql.path not in ('/agent_e2e','/agent_g3') or pg.path!=mysql.path or any(x.hostname not in ('127.0.0.1','localhost') for x in (mysql,pg,rabbit)):
        raise RuntimeError('G3 test requires dedicated matching loopback agent_g3/agent_e2e schemas/broker')
    root=Path(__file__).resolve().parents[2]
    logs=root/'.local'/'agent-p40-g4'/('parent-g3-'+uuid.uuid4().hex[:8]);logs.mkdir(parents=True)
    java_port,py_port=port(),port(); java_url=f'http://127.0.0.1:{java_port}';py_url=f'http://127.0.0.1:{py_port}'
    rt,pt,et=(uuid.uuid4().hex for _ in range(3));username='agop'+uuid.uuid4().hex[:10]; admin='agadmin'+uuid.uuid4().hex[:10];host='aghost'+uuid.uuid4().hex[:10];password=uuid.uuid4().hex
    env=dict(os.environ,PYTHONPATH=str(root/'agent-service'),AGENT_PG_DSN=os.environ['AGENT_E2E_PG_DSN'],AGENT_AMQP_URL=os.environ['AGENT_E2E_AMQP_URL'],
             AGENT_JAVA_BASE=java_url,AGENT_RUNTIME_JAVA_TOKEN=rt,AGENT_RUNTIME_API_TOKEN=pt,AGENT_EXECUTOR_JAVA_TOKEN=et,
             AGENT_DECLARE_TOPOLOGY='1',LS_SEED_ENABLED='true',LS_SEED_HOST_USERNAME=host,LS_SEED_HOST_PASSWORD=password,
             LS_SEED_OPERATOR_USERNAME=username,LS_SEED_OPERATOR_PASSWORD=password,LS_SEED_ADMIN_USERNAME=admin,LS_SEED_ADMIN_PASSWORD=password,
             LS_DB_URL=jdbc,LS_DB_USER=os.environ['AGENT_E2E_DB_USER'],LS_DB_PASSWORD=os.environ['AGENT_E2E_DB_PASSWORD'],LS_ORIGIN=java_url,LS_COOKIE_SECURE='false',
             SPRING_RABBITMQ_HOST=rabbit.hostname,SPRING_RABBITMQ_PORT=str(rabbit.port),SPRING_RABBITMQ_USERNAME=unquote(rabbit.username),SPRING_RABBITMQ_PASSWORD=unquote(rabbit.password),
             LS_AGENT_RUNTIME_TOKEN=rt,LS_AGENT_RUNTIME_BASE_URL=py_url,LS_AGENT_RUNTIME_API_TOKEN=pt,LS_AGENT_EXECUTOR_TOKEN=et,
             LS_AGENT_ENABLED='true',LS_AGENT_MESSAGING_ENABLED='true',LS_AGENT_ACTIONS_ENABLED='true')
    processes=[];handles=[];evidence=[]
    def start(name,args):
        handle=(logs/(name+'.log')).open('w',encoding='utf-8');handles.append(handle)
        proc=subprocess.Popen(args,cwd=root,env=env,stdout=handle,stderr=subprocess.STDOUT,creationflags=getattr(subprocess,'CREATE_NO_WINDOW',0));processes.append(proc)
        return proc
    def conn():return pymysql.connect(host=mysql.hostname,port=mysql.port or 3306,user=env['LS_DB_USER'],password=env['LS_DB_PASSWORD'],database=mysql.path[1:])
    def sql(query,args=(),write=False):
        c=conn()
        try:
            with c.cursor() as cursor:
                cursor.execute(query,args);result=cursor.fetchall() if cursor.description else ()
            if write:c.commit()
            return result
        finally:c.close()
    def session(user):
        browser=httpx.Client(base_url=java_url,timeout=5,headers={'Origin':java_url})
        for _ in range(4):
            login=browser.post('/api/v1/auth/login',json={'username':user,'password':password})
            if login.status_code!=401:break
            time.sleep(.75)
        login.raise_for_status();return browser,login.json()['userId']
    def state(browser,action_id):
        res=browser.get('/api/v1/ops/agent/actions/'+action_id);res.raise_for_status();return res.json()
    def unchanged(order,event):
        assert sql('select status,attempts from outbox_events where event_id=%s',(event,))==(('DEAD',8),)
        assert sql('select status from seckill_orders where id=%s',(order,))==(('PAID',),)
        assert sql('select count(*) from seckill_entitlements where order_id=%s',(order,))==((0,),)
        assert sql('select count(*) from ops_audit where audit_action=%s and target_id=%s',('OUTBOX_REPLAY',event))==((0,),)
    def seed(actor):
        order,event,campaign,reservation=(str(uuid.uuid4()) for _ in range(4))
        payload=json.dumps({'orderId':order,'campaignId':campaign,'reservationId':reservation,'userId':actor,'entitlementName':'synthetic'})
        sql("insert into seckill_orders(id,reservation_id,campaign_id,user_id,amount_fen,currency,entitlement_name,status,created_at,pay_by,ends_at) values(%s,%s,%s,%s,100,'CNY','synthetic','PAID',UTC_TIMESTAMP(6)-interval 10 minute,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",(order,reservation,campaign,actor),True)
        sql("insert into payment_notifications(notification_id,provider_payment_id,order_id,amount_fen,currency,result,outcome,created_at) values(%s,%s,%s,100,'CNY','SUCCEEDED','OK',UTC_TIMESTAMP(6)-interval 10 minute)",(str(uuid.uuid4()),str(uuid.uuid4()),order),True)
        sql("insert into outbox_events(event_id,event_type,event_version,aggregate_id,occurred_at,payload_json,status,attempts,next_attempt_at) values(%s,'seckill.entitlement.requested',1,%s,UTC_TIMESTAMP(6)-interval 10 minute,%s,'DEAD',8,UTC_TIMESTAMP(6))",(event,order,payload),True)
        return order,event
    clients=[]
    try:
        start('python-api',[sys.executable,'-m','uvicorn','agent_runtime.api:app_factory','--factory','--host','127.0.0.1','--port',str(py_port)])
        start('java',[env['AGENT_E2E_JAVA'],'-jar',env['AGENT_E2E_JAR'],'--server.address=127.0.0.1',f'--server.port={java_port}',
                      '--ls.agent.enabled=true','--ls.agent.messaging.enabled=true','--ls.agent.actions.enabled=true','--ls.messaging.enabled=true'])
        await_value('Java readiness',lambda: httpx.get(java_url+'/api/v1/health/ready').status_code==200)
        operator,owner=session(username);approver,_=session(admin);viewer,_=session(host);clients.extend([operator,approver,viewer])
        start('consumer',[sys.executable,'-m','agent_runtime.consumer']);start('worker',[sys.executable,'-m','agent_runtime.worker'])
        exec_client=httpx.Client(base_url=java_url,timeout=5,headers={'Authorization':'Bearer '+et});clients.append(exec_client)
        runtime_client=httpx.Client(base_url=java_url,timeout=5,headers={'Authorization':'Bearer '+rt});clients.append(runtime_client)

        def make_task(browser,actor):
            order,event=seed(actor)
            body={'clientRequestId':uuid.uuid4().hex,'prompt':'synthetic MQ review','domain':'MQ','filters':{'eventId':event}}
            created=browser.post('/api/v1/ops/agent/tasks',json=body);created.raise_for_status();task=created.json()['taskId']
            def report():
                res=browser.get('/api/v1/ops/agent/tasks/'+task);res.raise_for_status()
                result=res.json().get('runtime',{}).get('task',{}).get('result')
                return result if isinstance(result,dict) and result.get('suggestions') else None
            found=await_value('MQ report with exact candidate',report)
            suggestion=found['suggestions'][0]
            assert suggestion['eventId']==event and suggestion['eventType']=='seckill.entitlement.requested'
            def draft():
                res=browser.get('/api/v1/ops/agent/actions');res.raise_for_status()
                return next((a for a in res.json()['items'] if a['taskId']==task and a['status']=='DRAFT'),None)
            action=await_value('registered deterministic draft',draft)
            assert action['status']=='DRAFT'
            unchanged(order,event)
            return order,event,task,action

        # These request shapes intentionally match the frozen v1 P40 contract.
        def submit(browser,a):
            res=browser.post('/api/v1/ops/agent/actions/'+a['actionId']+'/submit',json={'expectedVersion':a['version'],'content':'synthetic application'})
            res.raise_for_status();return res.json()
        def decide(browser,a,decision):
            return browser.post('/api/v1/ops/agent/actions/'+a['actionId']+'/decision',json={'expectedVersion':a['version'],'decision':decision,'reason':'synthetic review'})
        def execute(a):return exec_client.post('/internal/agent/v1/actions/'+a['actionId']+'/execute')

        # Unapproved, wrong identity, reject: no business changes.
        order,event,task,a=make_task(operator,owner)
        assert execute(a).status_code in (403,409)
        assert runtime_client.post('/internal/agent/v1/actions/'+a['actionId']+'/execute').status_code in (401,403)
        assert viewer.get('/api/v1/ops/agent/actions').status_code==403
        a=submit(operator,a)
        assert execute(a).status_code in (403,409)
        rejected=decide(approver,a,'REJECT');rejected.raise_for_status()
        assert rejected.json()['status']=='REJECTED';assert execute(a).status_code in (403,409)
        unchanged(order,event);evidence.append({'case':'rejected_no_write','actionId':a['actionId']})

        # Independent admin must never approve their own application.
        admin_id=approver.get('/api/v1/auth/session').json()['userId']
        order,event,task,a=make_task(approver,admin_id);a=submit(approver,a)
        assert decide(approver,a,'APPROVE').status_code==403
        unchanged(order,event);evidence.append({'case':'self_approval_denied','actionId':a['actionId']})

        # Approved and then changed business snapshot: must not requeue.
        order,event,task,a=make_task(operator,owner);a=submit(operator,a)
        approved=decide(approver,a,'APPROVE');approved.raise_for_status();a=approved.json()
        sql('update outbox_events set attempts=9 where event_id=%s',(event,),write=True)
        changed=execute(a);assert changed.status_code in (200,403,409),changed.text
        assert sql('select status,attempts from outbox_events where event_id=%s',(event,))==(('DEAD',9),)
        assert sql('select count(*) from seckill_entitlements where order_id=%s',(order,))==((0,),)
        evidence.append({'case':'changed_preview_no_write','actionId':a['actionId']})

        # Approved then expired, with an unchanged event.
        order,event,task,a=make_task(operator,owner);a=submit(operator,a)
        approved=decide(approver,a,'APPROVE');approved.raise_for_status();a=approved.json()
        sql('update agent_actions set expires_at=UTC_TIMESTAMP()-interval 1 minute where id=%s',(a['actionId'],),write=True)
        expired=execute(a);assert expired.status_code in (200,403,409)
        unchanged(order,event);evidence.append({'case':'expired_no_write','actionId':a['actionId']})

        # Approval cannot survive human task reauthorization.
        order,event,task,a=make_task(operator,owner);a=submit(operator,a)
        approved=decide(approver,a,'APPROVE');approved.raise_for_status();a=approved.json()
        renew=operator.post('/api/v1/ops/agent/tasks/'+task+'/reauthorize',json={'expectedVersion':1});renew.raise_for_status()
        invalidated=execute(a);assert invalidated.status_code in (200,403,409)
        unchanged(order,event);evidence.append({'case':'rotated_grant_no_write','actionId':a['actionId']})

        # Approved action, lose the first response from the caller's perspective,
        # then the separate executor polls/reconciles the durable Java receipt.
        order,event,task,a=make_task(operator,owner);a=submit(operator,a)
        introduced=decide(approver,a,'APPROVE');introduced.raise_for_status();a=introduced.json()
        first=execute(a);first.raise_for_status()
        # Ignore the first receipt and repeat by stable action ID.
        repeat=execute(a);repeat.raise_for_status();result=repeat.json()
        assert result['status']=='ACCEPTED' and result['receipt']['result']=='QUEUED',result
        start('executor',[sys.executable,'-m','agent_runtime.executor'])
        verified=await_value('business entitlement verification',lambda:(v if (v:=state(operator,a['actionId'])).get('verification')=='VERIFIED' else None))
        assert sql('select count(*) from seckill_entitlements where order_id=%s',(order,))==((1,),)
        assert sql('select count(*) from outbox_events where aggregate_id=%s and event_type=%s',(order,'seckill.entitlement.requested'))==((1,),)
        assert sql('select count(*) from ops_audit where audit_action=%s and target_id=%s',('OUTBOX_REPLAY',event))==((1,),)
        evidence.append({'case':'approved_once_original_unchanged','actionId':a['actionId'],'eventId':event,'verification':verified.get('verification'),'receipt':verified.get('receipt')})

        # A separate positive case is actually taken by the executor process.
        order,event,task,a=make_task(operator,owner);a=submit(operator,a)
        approved=decide(approver,a,'APPROVE');approved.raise_for_status();a=approved.json()
        verified=await_value('executor verified',lambda:(v if (v:=state(operator,a['actionId'])).get('verification')=='VERIFIED' else None))
        assert sql('select count(*) from seckill_entitlements where order_id=%s',(order,))==((1,),)
        assert sql('select count(*) from ops_audit where audit_action=%s and target_id=%s',('OUTBOX_REPLAY',event))==((1,),)
        evidence.append({'case':'dedicated_executor_verified','actionId':a['actionId'],'eventId':event,'verification':verified['verification'],'receipt':verified['receipt']})

        (logs/'result.json').write_text(json.dumps({'status':'PASS','cases':evidence},indent=2),encoding='utf-8')
        print(json.dumps({'status':'PASS','cases':evidence,'logs':str(logs)},indent=2))
    finally:
        for client in clients:client.close()
        for proc in reversed(processes):
            if proc.poll() is None:proc.terminate()
        for proc in reversed(processes):
            try:proc.wait(timeout=8)
            except subprocess.TimeoutExpired:proc.kill();proc.wait(timeout=5)
        for handle in handles:handle.close()
        print('Stopped all parent test processes. Logs:',logs)


if __name__=='__main__':main()

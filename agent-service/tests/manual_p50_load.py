"""Small isolated baseline comparison, not a capacity or production benchmark."""
import json, os, subprocess, sys, time, uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import httpx, pymysql
from manual_e2e import port, await_value

def main():
 if os.getenv('P50_DISPOSABLE')!='YES': raise RuntimeError('disposable environment required')
 root=Path(__file__).resolve().parents[2]; logs=root/'.local'/'agent-p40-g4'/('p50-load-'+uuid.uuid4().hex[:8]);logs.mkdir(parents=True)
 java_port,py_port=port(),port(); url=f'http://127.0.0.1:{java_port}';pyurl=f'http://127.0.0.1:{py_port}'
 operator='p50op'+uuid.uuid4().hex[:9];host='p50host'+uuid.uuid4().hex[:8];password=uuid.uuid4().hex; rt,pt=uuid.uuid4().hex,uuid.uuid4().hex
 env=dict(os.environ,PYTHONPATH=str(root/'agent-service'),AGENT_PG_DSN='postgresql://agent_test:agent_test_local@127.0.0.1:55136/agent_p50',AGENT_AMQP_URL='amqp://agent_test:agent_test_local@127.0.0.1:55142/%2F',AGENT_JAVA_BASE=url,AGENT_RUNTIME_JAVA_TOKEN=rt,AGENT_RUNTIME_API_TOKEN=pt,AGENT_DECLARE_TOPOLOGY='1',LS_SEED_ENABLED='true',LS_SEED_HOST_USERNAME=host,LS_SEED_HOST_PASSWORD=password,LS_SEED_OPERATOR_USERNAME=operator,LS_SEED_OPERATOR_PASSWORD=password,LS_DB_URL='jdbc:mysql://127.0.0.1:55137/agent_p50?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true',LS_DB_USER='agent_test',LS_DB_PASSWORD='agent_test_local',LS_ORIGIN=url,LS_COOKIE_SECURE='false',LS_AGENT_RUNTIME_TOKEN=rt,LS_AGENT_RUNTIME_BASE_URL=pyurl,LS_AGENT_RUNTIME_API_TOKEN=pt,SPRING_RABBITMQ_HOST='127.0.0.1',SPRING_RABBITMQ_PORT='55142',SPRING_RABBITMQ_USERNAME='agent_test',SPRING_RABBITMQ_PASSWORD='agent_test_local')
 processes=[];files=[]
 def start(name,args):
  f=(logs/(name+'.log')).open('w',encoding='utf8');files.append(f);p=subprocess.Popen(args,cwd=root,env=env,stdout=f,stderr=subprocess.STDOUT,creationflags=getattr(subprocess,'CREATE_NO_WINDOW',0));processes.append(p);return p
 def stop(p):
  if p.poll() is None:p.terminate();p.wait(timeout=12)
 def java(active):
  p=start('java-active' if active else 'java-baseline',[os.environ['P50_JAVA'],'-jar',os.environ['P50_JAR'],'--server.address=127.0.0.1',f'--server.port={java_port}',f'--ls.agent.enabled={str(active).lower()}',f'--ls.agent.messaging.enabled={str(active).lower()}'])
  def ready():
   if p.poll() is not None:raise RuntimeError('Java exited before readiness; inspect logs')
   return httpx.get(url+'/api/v1/health/ready',timeout=2).status_code==200
  await_value('Java readiness',ready)
  return p
 def requests():
  client=httpx.Client(timeout=5)
  def one(_):
   t=time.perf_counter()
   try:
    r=client.get(url+'/api/v1/rooms/'+room)
    return (time.perf_counter()-t)*1000,r.status_code
   except httpx.HTTPError:return (time.perf_counter()-t)*1000,0
  with ThreadPoolExecutor(max_workers=4) as pool: rows=list(pool.map(one,range(200)))
  client.close()
  times=sorted(x[0] for x in rows)
  return {'requests':len(rows),'concurrency':4,'p95_ms':round(times[189],2),'technical_failures':sum(code!=200 for _,code in rows)}
 try:
  baseline=java(False)
  conn=pymysql.connect(host='127.0.0.1',port=55137,user='agent_test',password='agent_test_local',database='agent_p50')
  room=str(uuid.uuid4())
  with conn:
   with conn.cursor() as c:
    c.execute('select id from accounts where username=%s',(host,)); owner=c.fetchone()[0]
    c.execute("insert into rooms(id,host_id,title,cover_url,status,session_id) values(%s,%s,'synthetic room',null,'OFFLINE',null)",(room,owner))
   conn.commit()
  base=requests();stop(baseline)
  start('python-api',[sys.executable,'-m','uvicorn','agent_runtime.api:app_factory','--factory','--host','127.0.0.1','--port',str(py_port)])
  start('consumer',[sys.executable,'-m','agent_runtime.consumer']);start('worker',[sys.executable,'-m','agent_runtime.worker']);java(True)
  browser=httpx.Client(base_url=url,timeout=5,headers={'Origin':url})
  for _ in range(8):
   login=browser.post('/api/v1/auth/login',json={'username':operator,'password':password})
   if login.status_code==200:break
   time.sleep(.5)
  login.raise_for_status(); task_ids=[];accept=[];fail=[]
  def produce():
   for _ in range(20):
    t=time.perf_counter();r=browser.post('/api/v1/ops/agent/tasks',json={'clientRequestId':uuid.uuid4().hex,'prompt':'synthetic system check','domain':'SYS','filters':{}});accept.append((time.perf_counter()-t)*1000)
    if r.status_code==202:task_ids.append(r.json()['taskId'])
    else:fail.append(r.status_code)
  with ThreadPoolExecutor(max_workers=1) as pool:
   pending=pool.submit(produce);active=requests();pending.result()
  deadline=time.monotonic()+60;completed=0
  while time.monotonic()<deadline:
   completed=sum(1 for id in task_ids if browser.get('/api/v1/ops/agent/tasks/'+id).json().get('runtime',{}).get('task',{}).get('status') in ('SUCCEEDED','PARTIAL','FAILED','NEEDS_MANUAL'))
   if completed==len(task_ids):break
   time.sleep(1)
  result={'baseline':base,'agent_active':active,'agent_tasks':{'submitted':20,'accepted':len(task_ids),'technical_failures':fail,'acceptance_p95_ms':round(sorted(accept)[18],2),'observed_terminal':completed},'limitation':'Small same-host read-only synthetic comparison; not independent capacity or AC-10 acceptance.'}
  (logs/'result.json').write_text(json.dumps(result,indent=2),encoding='utf8');print(json.dumps({'result':result,'logs':str(logs)},indent=2));browser.close()
 finally:
  for p in reversed(processes):
   try:stop(p)
   except Exception:p.kill();p.wait(timeout=5)
  for f in files:f.close()
if __name__=='__main__':main()

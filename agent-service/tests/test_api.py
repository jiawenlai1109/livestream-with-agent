import unittest
from fastapi.testclient import TestClient
from agent_runtime.api import create_app
from agent_runtime.config import Settings


class FakeStore:
    def task(self, task_id):
        return {'task_id': task_id, 'status': 'QUEUED'} if task_id == 't1' else None
    def execution_summary(self, task_id):
        return {'tool_calls': 0}
    def events(self, task_id, after, limit):
        return [{'id': 3, 'kind': 'STARTED'}] if after < 3 else []


class ApiTests(unittest.TestCase):
    def test_health_requires_auth_and_fails_closed(self):
        class HealthStore(FakeStore):
            def health(self): return {'available': True, 'jobs': {'READY': 1}, 'actions': {}, 'quarantined': 0}
        client = TestClient(create_app(Settings('unused', 'http://java', 'java-secret', 'api-secret'), HealthStore()))
        self.assertEqual(client.get('/internal/runtime/v1/health').status_code, 401)
        self.assertEqual(client.get('/internal/runtime/v1/health', headers={'Authorization':'Bearer api-secret'}).json()['jobs'], {'READY':1})
        class Down(HealthStore):
            def health(self): raise RuntimeError('sensitive connection details')
        down = TestClient(create_app(Settings('unused', 'http://java', 'java-secret', 'api-secret'), Down()))
        response=down.get('/internal/runtime/v1/health', headers={'Authorization':'Bearer api-secret'})
        self.assertEqual(response.status_code,503)
        self.assertNotIn('sensitive',response.text)

    def test_access_and_pagination(self):
        app = create_app(Settings('unused', 'http://java', 'java-secret', 'api-secret'), FakeStore())
        client = TestClient(app)
        url = '/internal/runtime/v1/tasks/t1'
        self.assertEqual(client.get(url).status_code, 401)
        auth = {'Authorization': 'Bearer api-secret'}
        self.assertEqual(client.get(url, headers=auth).json()['status'], 'QUEUED')
        self.assertEqual(client.get(url, headers=auth).json()['execution'], {'tool_calls': 0})
        self.assertEqual(client.get(url + '/events?after=3', headers=auth).json(), {'items': []})
        self.assertEqual(client.get(url + '/events?limit=101', headers=auth).status_code, 422)
        self.assertEqual(client.get('/internal/runtime/v1/tasks/missing', headers=auth).status_code, 404)


if __name__ == '__main__': unittest.main()

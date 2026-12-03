import hmac
import uuid
from contextlib import asynccontextmanager
from fastapi import FastAPI, Header, HTTPException, Query, Request
from fastapi.responses import JSONResponse
from fastapi.exceptions import RequestValidationError
from .config import Settings
from .store import Store


def create_app(settings=None, store=None):
    settings = settings or Settings.from_env()
    store = store or Store(settings.pg_dsn)
    @asynccontextmanager
    async def lifespan(app):
        if hasattr(store, 'migrate'):
            store.migrate()
        yield
    app = FastAPI(title='Agent runtime internal API', docs_url=None, redoc_url=None, openapi_url=None, lifespan=lifespan)
    @app.exception_handler(HTTPException)
    async def http_error(request: Request, exc: HTTPException):
        return JSONResponse(status_code=exc.status_code, content={'code': 'UNAUTHORIZED' if exc.status_code == 401 else 'NOT_FOUND', 'message': str(exc.detail), 'requestId': str(uuid.uuid4())})
    @app.exception_handler(RequestValidationError)
    async def validation_error(request: Request, exc: RequestValidationError):
        return JSONResponse(status_code=422, content={'code': 'INVALID_REQUEST', 'message': 'Invalid request', 'requestId': str(uuid.uuid4())})
    def authorize(authorization):
        expected = 'Bearer ' + settings.api_token
        if not authorization or not hmac.compare_digest(authorization, expected):
            raise HTTPException(status_code=401, detail='Unauthorized')
    @app.get('/internal/runtime/v1/health')
    def health(authorization: str = Header(default='')):
        authorize(authorization)
        try:
            return store.health()
        except Exception:
            return JSONResponse(status_code=503, content={'available': False})

    @app.get('/internal/runtime/v1/tasks/{taskId}')
    def task(taskId: str, authorization: str = Header(default='')):
        authorize(authorization)
        value = store.task(taskId)
        if value is None:
            raise HTTPException(status_code=404, detail='Not found')
        return {'taskId': value['task_id'], 'status': value['status'], 'graphVersion': value.get('graph_version'), 'result': value.get('result'), 'updatedAt': value.get('updated_at'), 'execution': store.execution_summary(taskId)}
    @app.get('/internal/runtime/v1/tasks/{taskId}/events')
    def events(taskId: str, after: int = Query(default=0, ge=0), limit: int = Query(default=50, ge=1, le=100), authorization: str = Header(default='')):
        authorize(authorization)
        if store.task(taskId) is None:
            raise HTTPException(status_code=404, detail='Not found')
        return {'items': [{'id': e['id'], 'kind': e['kind'], 'details': e.get('details', {}), 'createdAt': e.get('created_at')} for e in store.events(taskId, after, limit)]}
    return app


def app_factory():
    return create_app()

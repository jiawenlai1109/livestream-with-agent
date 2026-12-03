"""Narrow structured routing; model outputs never include tools or permissions."""
from typing import Protocol


class RoutingModel(Protocol):
    def route(self, features: dict) -> dict: ...


def candidates(filters):
    if not isinstance(filters, dict):
        raise ValueError('filters must be an object')
    keys = set(filters)
    if keys in ({'eventId'}, {'aggregateId'}) or (keys in ({'kind'}, {'kind', 'from', 'to'}) and filters.get('kind') in ('PUBLISH', 'CONSUMER')):
        return {'MQ'}
    if keys == {'from', 'to'}:
        return {'BIZ'}
    if filters.get('kind') in ('gift', 'recharge', 'seckill') and keys in ({'kind', 'orderId'}, {'kind', 'orderIds'}, {'kind', 'from', 'to'}):
        return {'ORDER'}
    return set()


class FakeRoutingModel:
    def route(self, features):
        choices = features['candidates']
        return {'domain': choices[0] if len(choices) == 1 else None}


def route(domain, filters, model=None):
    if not isinstance(filters, dict):
        raise ValueError('filters must be an object')
    if domain in ('BIZ', 'ORDER', 'SYS', 'MQ'):
        return domain
    if domain != 'AUTO':
        raise ValueError('unsupported domain')
    if 'domains' in filters:
        from .graph import validate_plan
        validate_plan(filters)
        return 'MULTI'
    allowed = candidates(filters)
    # No prompt, values, tool IDs, credentials or authorizations enter the model.
    decision = (model or FakeRoutingModel()).route({'candidates': sorted(allowed)})
    if not isinstance(decision, dict) or set(decision) != {'domain'} or decision['domain'] not in allowed | {None}:
        raise ValueError('invalid structured routing decision')
    if len(allowed) != 1:
        return None
    return decision['domain']

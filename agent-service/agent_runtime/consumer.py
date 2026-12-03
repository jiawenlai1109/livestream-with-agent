import os
import pika
from .config import Settings
from .store import Store


def process_delivery(store, ch, method, body):
    """ACK only after inbox/job or quarantine transaction has committed."""
    try:
        store.ingest(body)
    except Exception:
        ch.basic_nack(method.delivery_tag, requeue=True)
        raise
    ch.basic_ack(method.delivery_tag)


def declare_topology(channel):
    channel.exchange_declare(exchange='livestream.agent.events', exchange_type='topic', durable=True)
    channel.exchange_declare(exchange='livestream.agent.dead', exchange_type='direct', durable=True)
    channel.queue_declare(queue='livestream.agent.ingress.v1.failed', durable=True)
    channel.queue_bind(queue='livestream.agent.ingress.v1.failed', exchange='livestream.agent.dead', routing_key='failed')
    channel.queue_declare(queue='livestream.agent.ingress.v1', durable=True, arguments={'x-dead-letter-exchange': 'livestream.agent.dead', 'x-dead-letter-routing-key': 'failed'})
    channel.queue_bind(queue='livestream.agent.ingress.v1', exchange='livestream.agent.events', routing_key='agent.#')


def main():
    settings = Settings.from_env()
    if not settings.amqp_url:
        raise RuntimeError('AGENT_AMQP_URL is required')
    store = Store(settings.pg_dsn)
    store.migrate()
    connection = pika.BlockingConnection(pika.URLParameters(settings.amqp_url))
    channel = connection.channel()
    if os.getenv('AGENT_DECLARE_TOPOLOGY') == '1':
        declare_topology(channel)
    channel.basic_qos(prefetch_count=1)
    def consume(ch, method, properties, body):
        process_delivery(store, ch, method, body)
    channel.basic_consume('livestream.agent.ingress.v1', consume)
    channel.start_consuming()


if __name__ == '__main__':
    main()

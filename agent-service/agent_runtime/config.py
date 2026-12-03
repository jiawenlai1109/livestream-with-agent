import os
from dataclasses import dataclass


@dataclass(frozen=True)
class Settings:
    pg_dsn: str
    java_base: str
    java_token: str
    api_token: str
    amqp_url: str = ""
    max_queries: int = 12
    lease_seconds: int = 60
    max_active: int = 2

    @classmethod
    def from_env(cls):
        required = ["AGENT_PG_DSN", "AGENT_JAVA_BASE", "AGENT_RUNTIME_JAVA_TOKEN", "AGENT_RUNTIME_API_TOKEN"]
        values = [os.environ.get(k, "") for k in required]
        if not all(values):
            raise RuntimeError("Missing required runtime configuration: " + ", ".join(k for k, v in zip(required, values) if not v))
        if values[2] == values[3]:
            raise RuntimeError("Java client and internal API credentials must differ")
        try:
            cap = int(os.getenv("AGENT_MAX_ACTIVE", "2"))
            if not 1 <= cap <= 32: raise ValueError()
        except ValueError:
            raise RuntimeError("AGENT_MAX_ACTIVE must be an integer between 1 and 32")
        return cls(*values, amqp_url=os.getenv("AGENT_AMQP_URL", ""), max_active=cap)

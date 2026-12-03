"""Isolated MySQL implementation for the limited self-developed state machine."""
import json
import os
from contextlib import contextmanager

import pymysql


class MysqlStore:
    def __init__(self):
        # Fixed synthetic account, database and loopback only.
        self.db = pymysql.connect(host="127.0.0.1", port=int(os.environ["CAG0_MYSQL_PORT"]),
                                  database="cag0_only", user="cag0", password="cag0-synthetic",
                                  autocommit=True, connect_timeout=5,
                                  ssl={"check_hostname": False})

    def close(self):
        self.db.close()

    def execute(self, query, params=()):
        with self.db.cursor() as cursor:
            cursor.execute(query, params)
            return cursor.rowcount

    def row(self, query, params=()):
        with self.db.cursor() as cursor:
            cursor.execute(query, params)
            return cursor.fetchone()

    @contextmanager
    def transaction(self):
        self.db.begin()
        try:
            yield
            self.db.commit()
        except BaseException:
            self.db.rollback()
            raise

    def version(self):
        return self.row("SELECT VERSION()")[0]

    def setup(self):
        for sql in [
            "CREATE TABLE IF NOT EXISTS cag0_lease(task varchar(100) primary key, epoch bigint not null)",
            "CREATE TABLE IF NOT EXISTS cag0_runtime(task varchar(100) primary key, epoch bigint not null, state JSON not null)",
            "CREATE TABLE IF NOT EXISTS cag0_jobs(task varchar(100) primary key, action_id varchar(100) not null, receipt JSON)",
            "CREATE TABLE IF NOT EXISTS cag0_inbox(source varchar(60),event_id varchar(100),digest varchar(64),primary key(source,event_id))",
            "CREATE TABLE IF NOT EXISTS cag0_ingress_jobs(source varchar(60),event_id varchar(100),primary key(source,event_id))",
        ]:
            self.execute(sql)

    @contextmanager
    def guard(self, task):
        name = "cag0:" + task
        assert len(name) <= 64
        got = self.row("SELECT GET_LOCK(%s,0)", (name,))[0] == 1
        if not got:
            yield None
            return
        try:
            self.execute("INSERT INTO cag0_lease VALUES (%s,1) ON DUPLICATE KEY UPDATE epoch=epoch+1", (task,))
            yield self.epoch(task)
        finally:
            self.row("SELECT RELEASE_LOCK(%s)", (name,))

    def epoch(self, task):
        row = self.row("SELECT epoch FROM cag0_lease WHERE task=%s", (task,))
        return row[0] if row else 0

    def load(self, task):
        row = self.row("SELECT state FROM cag0_runtime WHERE task=%s", (task,))
        return json.loads(row[0]) if row else None

    def put(self, task, epoch, state):
        with self.transaction():
            current = self.row("SELECT epoch FROM cag0_lease WHERE task=%s FOR UPDATE", (task,))
            if not current or current[0] != epoch:
                return False
            value = json.dumps(state)
            self.execute("INSERT INTO cag0_runtime VALUES (%s,%s,%s) ON DUPLICATE KEY UPDATE epoch=%s,state=%s",
                         (task, epoch, value, epoch, value))
        return True

    def queue(self, task, action):
        self.execute("INSERT INTO cag0_jobs VALUES (%s,%s,NULL) ON DUPLICATE KEY UPDATE task=task", (task, action))
        assert self.job(task)[0] == action

    def job(self, task):
        row = self.row("SELECT action_id,receipt FROM cag0_jobs WHERE task=%s", (task,))
        return (row[0], json.loads(row[1]) if row[1] else None) if row else None

    def receipt(self, task, result):
        self.execute("UPDATE cag0_jobs SET receipt=%s WHERE task=%s", (json.dumps(result), task))

    def ingest(self, source, eid, digest):
        with self.transaction():
            written = self.execute("INSERT INTO cag0_inbox VALUES (%s,%s,%s) ON DUPLICATE KEY UPDATE event_id=event_id",
                                   (source, eid, digest))
            old = self.row("SELECT digest FROM cag0_inbox WHERE source=%s AND event_id=%s FOR UPDATE",
                           (source, eid))[0]
            if old != digest:
                raise ValueError("conflicting event identity")
            self.execute("INSERT INTO cag0_ingress_jobs VALUES (%s,%s) ON DUPLICATE KEY UPDATE event_id=event_id", (source, eid))
        return written == 1

    def ingress_count(self, source, eid):
        return self.row("SELECT count(*) FROM cag0_ingress_jobs WHERE source=%s AND event_id=%s", (source, eid))[0]

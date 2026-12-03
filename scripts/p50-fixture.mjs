import { execFileSync } from 'node:child_process'
import { createHash, randomUUID } from 'node:crypto'
import { writeFileSync } from 'node:fs'

const container = 'livestream-p50-review-mysql-1'
export const dockerContext = process.env.P50_DOCKER_CONTEXT || 'desktop-linux'
const schema = process.env.P50_MYSQL_DATABASE ?? 'livestream'
if (!/^livestream(?:_p50_[a-z0-9_]+)?$/.test(schema)) throw new Error('Expected an isolated P50 schema')
const id = () => randomUUID()
export const safeId = value => {
  if (!/^[a-f0-9-]{36}$/.test(value)) throw new Error('Invalid fixture identifier')
  return `'${value}'`
}

export function database(statement) {
  return execFileSync('docker', ['--context', dockerContext, 'exec', '-i', '-e',
    `MYSQL_PWD=${process.env.P50_MYSQL_PASSWORD ?? 'local-password'}`, container,
    'mysql', '-N', '-B', '-ulivestream', schema], {
    input: statement, encoding: 'utf8', maxBuffer: 8 * 1024 * 1024, timeout: 90000, windowsHide: true,
  }).trim()
}

const date = () => new Date().toISOString()
const prefix = () => id().slice(0, 8)
function insert(table, values, columns = '') {
  const chunkSize = 250
  const commands = []
  for (let i = 0; i < values.length; i += chunkSize) {
    commands.push(`INSERT INTO ${table}${columns} VALUES ${values.slice(i, i + chunkSize).join(',')};`)
  }
  database(commands.join('\n'))
}

if (process.argv[1]?.endsWith('p50-fixture.mjs')) {
  const output = process.argv[2]
  if (!output) throw new Error('Usage: node scripts/p50-fixture.mjs <fixture.json>')
  if (database('SELECT DATABASE()') !== schema) throw new Error('Wrong isolated fixture database')
  const tag = prefix()
  const host = id()
  const users = Array.from({ length: 10000 }, (_, i) => ({ id: id(), token: id() + id(),
    room: i < 5000 ? 0 : 1 + Math.floor((i - 5000) / 100) }))
  const rooms = Array.from({ length: 51 }, () => ({ id: id(), session: id() }))
  insert('accounts', [`('${host}','p50-${tag}-host','fixture','HOST')`,
    ...users.map((user, i) => `('${user.id}','p50-${tag}-${i}','fixture','VIEWER')`)])
  insert('rooms', rooms.map((room, i) => `('${room.id}','${host}','P50 ${tag} room ${i}',NULL,'LIVE','${room.session}')`))
  insert('live_sessions', rooms.map(room => `('${room.session}','${room.id}',UTC_TIMESTAMP(),NULL)`), ' (id,room_id,started_at,ended_at)')
  insert('account_sessions', users.map(user => {
    const digest = createHash('sha256').update(user.token).digest('hex')
    return `('${digest}','${user.id}',UTC_TIMESTAMP(6)+INTERVAL 6 HOUR)`
  }))
  const balance = 50000
  insert('wallets', users.map(user => `('${user.id}',${balance})`))
  insert('wallet_ledger', users.map(user => `('${id()}','${user.id}','OPENING','${id()}',${balance},${balance},UTC_TIMESTAMP(6))`))
  const fixture = { tag, host, date: date(), origin: process.env.P50_ORIGIN || 'http://127.0.0.1:5173',
    nodes: [process.env.P50_NODE_A || 'http://127.0.0.1:18086',
      process.env.P50_NODE_B || 'http://127.0.0.1:18087'], users, rooms, balance }
  writeFileSync(output, JSON.stringify(fixture) + '\n')
  console.log(JSON.stringify({ date: fixture.date, tag, accounts: users.length, rooms: rooms.length,
    connectionDistribution: [5000, ...Array(50).fill(100)], openingCoinsPerAccount: balance }))
}

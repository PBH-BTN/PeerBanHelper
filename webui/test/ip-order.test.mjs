import assert from 'node:assert/strict'
import { test } from 'node:test'
import { compareIpWords, ipWords } from '../src/utils/ip.ts'

test('compares IPv6 words numerically across compressed and expanded addresses', () => {
  const addresses = ['2001:db8::2', '2001:db8::f', '2001:db8::10', '2001:db8:0:1::']
  const reversed = addresses.toReversed().map((ip) => ipWords(ip))
  assert.deepEqual(
    reversed.sort(compareIpWords),
    addresses.map((ip) => ipWords(ip))
  )
  assert.equal(compareIpWords(ipWords('2001:db8::f'), ipWords('2001:DB8:0:0:0:0:0:000F')), 0)
})

test('orders IPv4 octets numerically before IPv6 and normalizes embedded IPv4', () => {
  assert.ok(compareIpWords(ipWords('192.0.2.9'), ipWords('192.0.2.10')) < 0)
  assert.ok(compareIpWords(ipWords('192.0.2.10'), ipWords('::1')) < 0)
  assert.equal(compareIpWords(ipWords('::ffff:192.0.2.1'), ipWords('::ffff:c000:201')), 0)
})

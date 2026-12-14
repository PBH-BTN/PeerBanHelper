import { ipVersion } from 'is-ip'

export function ipWords(address: string, version = ipVersion(address)): number[] {
  if (!version) return []
  if (version === 4) return address.split('.').map(Number)

  // URL normalizes embedded IPv4 octets to hex and compresses the longest zero run.
  const canonical = new URL(`http://[${address.split('%')[0]}]/`).hostname.slice(1, -1)
  const [left, right] = canonical.split('::')
  const before = left ? left.split(':') : []
  const after = right ? right.split(':') : []
  return [...before, ...Array(8 - before.length - after.length).fill('0'), ...after].map((word) =>
    parseInt(word, 16)
  )
}

export function compareIpWords(left: number[], right: number[]) {
  if (left.length !== right.length) return left.length - right.length
  for (let i = 0; i < left.length; i++) {
    const diff = left[i]! - right[i]!
    if (diff) return diff
  }
  return 0
}

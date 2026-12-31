/**
 * Built-in public GitHub mirrors, kept in sync with FeatureFlags.MIRRORS on the
 * Android side. Each one is used as a URL prefix:
 *   https://gh-proxy.com/https://github.com/owner/repo/archive/main.zip
 */
export const MIRROR_SOURCES = [
  { id: 'ghproxy', name: 'gh-proxy', prefix: 'https://gh-proxy.com/' },
  { id: 'ghproxyorg', name: 'gh-proxy.org', prefix: 'https://gh-proxy.org/' },
  { id: 'kdns', name: 'kdns', prefix: 'https://xsadwsd.kdns.fr/' },
  { id: 'ednovas', name: 'ednovas', prefix: 'https://github.ednovas.xyz/' },
  { id: 'ghproxynet', name: 'ghproxy.net', prefix: 'https://ghproxy.net/' },
]

/**
 * Prefix for the mirror that should be used: the measured-fastest source wins,
 * then a pinned index, then the first built-in source.
 */
export function mirrorPrefix(index = -1, fastest = ''): string {
  const byName = fastest ? MIRROR_SOURCES.find((s) => s.name === fastest) : undefined
  if (byName) return byName.prefix
  if (index >= 0 && MIRROR_SOURCES[index]) return MIRROR_SOURCES[index].prefix
  return MIRROR_SOURCES[0].prefix
}

export function mirrorCloneUrl(full: string, index = -1, fastest = ''): string {
  return `${mirrorPrefix(index, fastest)}https://github.com/${full}.git`
}

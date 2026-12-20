/**
 * Built-in public GitHub mirrors, kept in sync with FeatureFlags.MIRRORS on the
 * Android side. Each one is used as a URL prefix:
 *   https://gh-proxy.com/https://github.com/owner/repo/archive/main.zip
 */
export const MIRROR_SOURCES = [
  { id: 'ghproxy', name: 'gh-proxy', prefix: 'https://gh-proxy.com/' },
  { id: 'ghproxynet', name: 'ghproxy.net', prefix: 'https://ghproxy.net/' },
]

export function mirrorPrefix(index = 0): string {
  return (MIRROR_SOURCES[index] || MIRROR_SOURCES[0]).prefix
}

export function mirrorCloneUrl(full: string, index = 0): string {
  return `${mirrorPrefix(index)}https://github.com/${full}.git`
}

import type { Listing } from './im/types'

const covers = import.meta.glob('./item-*.svg', { eager: true, import: 'default' }) as Record<string, string>

export function cover(listing: Listing) {
  const index = ({ '201': 3, '202': 4 } as Record<string, number>)[listing.id] ?? Number(listing.id) - 100
  const src = listing.image || covers['./item-' + index + '.svg']
  return src ? { backgroundImage: 'url(' + JSON.stringify(src) + ')' } : undefined
}

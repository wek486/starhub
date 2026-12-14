// Wire types shared with the server's /api/v1 IM endpoints (see apps/web/src/im/engine.ts and
// client.ts for the browser's version of the same protocol). The desktop build adds `file` to
// Message for FILE-type attachments; everything else matches the web shapes 1:1.
export type Card = {
  listingId: string
  title: string
  priceCent: number
  image: string | null
}

export type FileInfo = {
  id: string
  name: string
  size: number
  sha256: string
}

export type Message = {
  id: string
  conversationId: string
  seq: number
  senderId: string
  clientMsgId: string
  type: string
  text: string | null
  card: Card | null
  file: FileInfo | null
  createdAt: string
}

export type Page = {
  items: Message[]
  lastSeq: number
  readSeq: number
  peerReadSeq: number
  hasMore: boolean
}

export type Listing = {
  id: string
  title: string
  priceCent: number
  image: string | null
  status: string | null
  available: boolean
}

export type LastMessage = {
  seq: number
  type: string
  preview: string
  senderId: string
  createdAt: string
}

export type Conversation = {
  id: string
  role: 'BUYER' | 'SELLER'
  listing: Listing
  peer: { id: string; name: string }
  lastSeq: number
  readSeq: number
  peerReadSeq: number
  unread: number
  lastMessage: LastMessage | null
  updatedAt: string
  canSend: boolean
  notice: string | null
  created: boolean
}

export type Errand = {
  dining?: boolean
  id: string
  requesterId: string
  runnerId: string | null
  title: string
  pickup: string
  dropoff: string
  note: string
  rewardCent: number
  state: string
  epoch: number
  reassigned: number
  deadlineAt: string
  createdAt: string
  updatedAt: string
  role: 'requester' | 'runner' | 'viewer'
}
export type Runner = { userId: string; intro: string; state: string; reviewReason: string; updatedAt: string }
export type Notice = { id: number; errandId: string; state: string; message: string; title: string; read: boolean; createdAt: string }
export type Topic = {
  id: string
  authorId: string
  authorName: string
  kind: 'POST' | 'LOST' | 'FOUND'
  title: string
  body: string
  place: string
  state: string
  hiddenReason: string
  commentCount: number
  reportCount: number
  createdAt: string
  mine: boolean
}
export type TopicComment = { id: string; authorName: string; body: string; createdAt: string }
export type CampusEvent = {
  id: string
  organizerName: string
  title: string
  place: string
  detail: string
  startsAt: string
  endsAt: string
  capacity: number
  enrolled: number
  checkedIn: number
  state: string
  checkinCode: string | null
  myState: string | null
  myCheckedInAt: string | null
  organizer: boolean
  cover: { id: string; url: string } | null
}

// V0.14 notification center
export type AppNotice = { id: string; kind: string; title: string; body: string; link: string; read: boolean; createdAt: string }
export type NoticePage = {
  unread: { total: number; byKind: Record<string, number> }
  items: AppNotice[]
  nextBefore: string | null
}

export type Errand = {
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

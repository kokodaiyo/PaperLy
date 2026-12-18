import type { DefenseOutcome } from './api'

const campusTime = new Intl.DateTimeFormat('sv-SE', {
  timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'short',
})

export function defenseTime(instant: string) { return campusTime.format(new Date(instant)) }

export function sessionTime(startsAt: string, endsAt: string) {
  return `${defenseTime(startsAt)}–${defenseTime(endsAt).slice(11)}`
}

export function inputTime(instant: string) { return defenseTime(instant).replace(' ', 'T') }

const statusLabels: Record<string, string> = {
  NOT_SUBMITTED: '未提交报告', PENDING_REVIEW: '待指导审核', CHANGES_REQUESTED: '报告待修改',
  ELIGIBLE: '审核通过待预约', BOOKED: '已预约待答辩', DEFENSE_STARTED: '已进入答辩',
  IN_PROGRESS: '答辩中', AWAITING_RESULT: '待结果发布', PUBLISHED: '已发布', CORRECTING: '结果更正中',
  COMPLETED: '开题完成', REVISION_REQUIRED: '答辩后待修改', AWAITING_REVISION_REVIEW: '待指导验收',
  AWAITING_FOLLOWUP_REVIEW: '后续答辩前待指导审核', AWAITING_FOLLOWUP_ASSIGNMENT: '待安排后续答辩',
  AWAITING_REASSIGNMENT: '待重新安排答辩',
  PENDING: '待评分', DRAFT: '评分草稿', RETURNED: '退回待重交', SUBMITTED: '评分已提交', LOCKED: '评分已锁定',
  SCHEDULED: '待开始', STARTED: '进行中', ENDED: '已结束', MOVED: '已延期至其他场次',
  ACTIVE: '已安排', CANCELLED: '已取消', USED: '已参加场次',
}

export function defenseStatus(status: string) { return statusLabels[status] ?? status }

export const defenseOutcomes: Record<DefenseOutcome, string> = {
  PASS: '通过，无需修改', PASS_WITH_REVISION: '通过，需要修改', FAIL: '不通过',
}

import type { Breadcrumb } from './BreadcrumbNav.vue'
import type { ReportTab } from './reportSections'
import { reportDetailPath, reportSections } from './reportSections'

const uuid = '[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}'

export const accountsPath = '#/home'
export const templatePath = '#/admin/report-template'
export const advisorStudentsPath = '#/advisor/students'
export const advisorTasksPath = '#/advisor/tasks'
export const advisorStudentPath = (id: string) => `${advisorStudentsPath}/${id}`
export const adminProgressPath = (id: string) => `#/admin/students/${id}/progress`
export const adminCorrectionPath = (studentId: string, roundId: string) => `${adminProgressPath(studentId)}/correction/${roundId}`
export const adminCorrectionHistoryPath = (studentId: string, roundId: string) => `${adminProgressPath(studentId)}/history/${roundId}`
export const advisorTaskPath = (id: string) => `${advisorTasksPath}/${id}`
export const teacherSessionPath = (id: string) => `#/defense-teacher/sessions/${id}`
export const teacherRoundPath = (id: string) => `#/defense-teacher/rounds/${id}`

export const createAccountPath = '#/admin/users/create'
export const importAccountsPath = '#/admin/users/import'
export const assignAdvisorPath = (id: string) => `#/admin/users/${id}/advisor`

export interface AccountRoute {
  page: 'create' | 'import' | 'assign'
  title: string
  studentId?: string
}

export function accountRoute(hash: string): AccountRoute | undefined {
  if (hash === createAccountPath) return { page: 'create', title: '创建账号' }
  if (hash === importAccountsPath) return { page: 'import', title: 'Excel 批量导入' }
  const studentId = hash.match(new RegExp(`^#/admin/users/(${uuid})/advisor$`))?.[1]
  return studentId ? { page: 'assign', title: '分配导师', studentId } : undefined
}

export const adminDefensePath = '#/admin/defense'
export const adminGroupsPath = `${adminDefensePath}/groups`
export const adminSessionsPath = `${adminDefensePath}/sessions`
export const adminTeacherWorkPath = `${adminDefensePath}/teachers`
export const adminSessionPath = (id: string) => `${adminSessionsPath}/${id}`

export const sessionActions = {
  create: '新建场次', edit: '调整场次', postpone: '整场延期', transfer: '整场移至其他场次',
} as const
export const assignmentActions = {
  assign: '安排学生答辩', move: '调整学生场次', cancel: '取消学生安排',
} as const
export type SessionAction = keyof typeof sessionActions
export type AssignmentAction = keyof typeof assignmentActions
export interface AdminDefenseRoute {
  tab: 'sessions' | 'groups' | 'teachers'
  breadcrumbs: Breadcrumb[]
  groupEditor?: { id?: string }
  sessionId?: string
  sessionEditor?: SessionAction
  assignmentEditor?: AssignmentAction
  assignmentId?: string
}

export function adminDefenseRoute(hash: string): AdminDefenseRoute | undefined {
  const group = hash.match(new RegExp(`^${adminGroupsPath}(?:/(new|(${uuid})/edit))?$`))
  if (group) return {
    tab: 'groups',
    breadcrumbs: [{ label: '答辩组', href: adminGroupsPath },
      ...(group[1] ? [{ label: group[2] ? '编辑答辩组' : '新建答辩组' }] : [])],
    groupEditor: group[1] ? { id: group[2] } : undefined,
  }
  if (hash === adminTeacherWorkPath) return { tab: 'teachers', breadcrumbs: [{ label: '老师评审进度' }] }
  const sessionsCrumb = { label: '场次与名单', href: adminSessionsPath }
  if (hash === adminDefensePath || hash === adminSessionsPath) return { tab: 'sessions', breadcrumbs: [sessionsCrumb] }
  if (hash === `${adminSessionsPath}/new`) return {
    tab: 'sessions', breadcrumbs: [sessionsCrumb, { label: sessionActions.create }], sessionEditor: 'create',
  }
  const session = hash.match(new RegExp(`^${adminSessionsPath}/(${uuid})(?:/(edit|postpone|transfer|assign)|/assignments/(${uuid})/(move|cancel))?$`))
  if (!session?.[1]) return
  const sessionId = session[1]
  const action = session[2] ?? session[4]
  const breadcrumbs = [sessionsCrumb, { label: '场次安排', href: adminSessionPath(sessionId) }]
  if (action === 'assign' || action === 'move' || action === 'cancel') return {
    tab: 'sessions', sessionId, assignmentEditor: action, assignmentId: session[3],
    breadcrumbs: [...breadcrumbs, { label: assignmentActions[action] }],
  }
  if (action === 'edit' || action === 'postpone' || action === 'transfer') return {
    tab: 'sessions', sessionId, sessionEditor: action, breadcrumbs: [...breadcrumbs, { label: sessionActions[action] }],
  }
  return { tab: 'sessions', sessionId, breadcrumbs }
}

export const reportUploadPath = (tab: ReportTab) => `${reportDetailPath(tab)}/upload`
export function reportUploadTitle(hash: string, tab: ReportTab | null) {
  if (!tab || hash !== reportUploadPath(tab)) return
  if (tab === 'courses') return '上传课程 Excel'
  const section = reportSections.find(item => item.key === tab)
  if (section) return `上传${section.label} Word`
}

export const pdfPath = (parent: string, fileId: string) => `${parent}/pdf/${fileId}`
export const opinionsPath = (parent: string, resultId: string) => `${parent}/opinions/${resultId}`
export function splitPreviewRoute(hash: string) {
  const match = hash.match(new RegExp(`^(.*)/(pdf|opinions)/(${uuid})$`))
  return {
    page: match?.[1] ?? hash,
    fileId: match?.[2] === 'pdf' ? match[3] : undefined,
    resultId: match?.[2] === 'opinions' ? match[3] : undefined,
  }
}

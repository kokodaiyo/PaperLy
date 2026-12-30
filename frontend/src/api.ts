export type Role = 'STUDENT' | 'TEACHER' | 'ADMIN'
export interface Me {
  id: string
  loginName: string
  name: string
  role: Role
  studentNumber: string | null
  college: string | null
  major: string | null
  className: string | null
  advisorId: string | null
  supervisor: string | null
}
export interface User extends Omit<Me, 'studentNumber'> { enabled: boolean }
export interface Page<T> { items: T[]; total: number; page: number; size: number }
export interface CreateUser {
  loginName: string; name: string; role: 'STUDENT' | 'TEACHER'
  college?: string; major?: string; className?: string
}
export interface ImportRow extends Omit<CreateUser, 'role'> { role: string; rowNumber: number; errors: { field: string; message: string }[] }
export interface ImportPreview {
  previewId: string | null; fileName: string; totalRows: number; errorRows: number
  canConfirm: boolean; expiresAt: string | null; rows: ImportRow[]
}
export interface ImportReceipt { previewId: string; importedCount: number; confirmedAt: string }
export interface Plan { startDate: string; endDate: string; work: string; outcome: string }
export interface Draft {
  id: string
  revision: number
  topic: string
  reportDate: string | null
  plans: Plan[]
  updatedAt: string
  courses: Course[]
  sections: Record<string, FileInfo>
  editable: boolean
}
export interface ErrorBody {
  code: string
  message: string
  details: { field: string; message: string }[]
  traceId: string
  timestamp?: string
}
export class ApiError extends Error {
  constructor(public status: number, public body: ErrorBody) { super(body.message) }
}
export function errorBody(error: unknown): ErrorBody {
  return error instanceof ApiError ? error.body : {
    code: 'UNKNOWN_ERROR', message: '操作失败，请稍后重试', details: [], traceId: '',
  }
}

let csrfPromise: Promise<{ token: string; headerName: string }> | null = null
function clearCsrf() { csrfPromise = null }
async function csrf() {
  csrfPromise ??= request<{ token: string; headerName: string }>('/auth/csrf').catch(error => {
    clearCsrf(); throw error
  })
  return csrfPromise
}

async function request<T>(path: string, method = 'GET', body?: unknown, options: {
  headers?: HeadersInit; retryCsrf?: boolean; timeoutMs?: number
} = {}): Promise<T> {
  const headers = new Headers(options.headers)
  if (body !== undefined && !(body instanceof FormData)) headers.set('Content-Type', 'application/json')
  if (!['GET', 'HEAD', 'OPTIONS'].includes(method)) {
    const token = await csrf()
    headers.set(token.headerName, token.token)
  }
  const controller = new AbortController()
  const timer = window.setTimeout(() => controller.abort(), options.timeoutMs ?? 15_000)
  try {
    const response = await fetch(`/api/v1${path}`, {
      method, headers, credentials: 'same-origin',
      body: body instanceof FormData ? body : body === undefined ? undefined : JSON.stringify(body), signal: controller.signal,
    })
    const data = response.status === 204 ? null : await response.json().catch(() => null)
    if (!response.ok) {
      if (response.status === 403 && data?.code === 'CSRF_INVALID' && options.retryCsrf !== false) {
        clearCsrf()
        return request<T>(path, method, body, { ...options, retryCsrf: false })
      }
      if (response.status === 401 && path !== '/auth/login') {
        clearCsrf()
        window.dispatchEvent(new Event('paperly:session-expired'))
      }
      throw new ApiError(response.status, {
        code: data?.code ?? 'SERVICE_UNAVAILABLE',
        message: data?.message ?? (response.status === 413 ? '上传文件超过大小限制，请分批上传' : '暂时无法连接服务，请稍后重试'),
        details: data?.details ?? [], traceId: data?.traceId ?? response.headers.get('X-Trace-Id') ?? '',
      })
    }
    return data as T
  } catch (error) {
    if (error instanceof ApiError) throw error
    throw new ApiError(0, { code: 'NETWORK_ERROR', message: '连接服务失败或等待超时。输入已保留，请检查服务后重试。', details: [], traceId: '' })
  } finally { window.clearTimeout(timer) }
}

const draftPath = '/me/opening-report/draft'
export const api = {
  me: () => request<Me>('/me'),
  login: async (loginName: string, password: string) => {
    const user = await request<Me>('/auth/login', 'POST', { loginName, password })
    clearCsrf()
    return user
  },
  logout: async () => { await request<void>('/auth/logout', 'POST'); clearCsrf() },
  changePassword: async (oldPassword: string, newPassword: string) => {
    await request<void>('/me/password', 'PATCH', { oldPassword, newPassword }); clearCsrf()
  },
  users: (params: { role?: string; enabled?: string; progress?: string; q?: string; page?: number; size?: number } = {}) => {
    const query = new URLSearchParams()
    for (const [key, value] of Object.entries(params)) if (value !== '' && value !== undefined) query.set(key, String(value))
    return request<Page<User>>(`/admin/users?${query}`)
  },
  createUser: (body: CreateUser) => request<User>('/admin/users', 'POST', body),
  previewUserImport: (file: File) => {
    const form = new FormData(); form.set('file', file)
    return request<ImportPreview>('/admin/users/import/preview', 'POST', form, { timeoutMs: 60_000 })
  },
  confirmUserImport: (previewId: string) => request<ImportReceipt>('/admin/users/import/confirm', 'POST', { previewId }, { timeoutMs: 600_000 }),
  assignAdvisor: (studentId: string, advisorId: string) => request<User>(`/admin/students/${studentId}/advisor`, 'PUT', { advisorId }),
  setEnabled: (id: string, enabled: boolean) => request<User>(`/admin/users/${id}/status`, 'PATCH', { enabled }),
  resetPassword: (id: string) => request<void>(`/admin/users/${id}/password-reset`, 'POST'),
  students: (page = 0) => request<Page<User>>(`/advisor/students?page=${page}&size=20`),
  student: (id: string) => request<User>(`/advisor/students/${id}`),
  draft: () => request<Draft>(draftPath),
  createDraft: () => request<Draft>(draftPath, 'POST'),
  saveBasicInfo: (expectedRevision: number, topic: string, reportDate: string | null) =>
    request<Draft>(`${draftPath}/basic-info`, 'PATCH', { expectedRevision, topic, reportDate }),
  savePlans: (expectedRevision: number, plans: Plan[]) => request<Draft>(`${draftPath}/plan`, 'PUT', { expectedRevision, plans }),
}

export interface FileInfo { id: string; kind: string; fileName: string; bytes: number; sha256: string }
export interface Course { name: string; credits: number; grade: string }
export interface CourseRow extends Course { rowNumber: number; errors: { field: string; message: string }[] }
export interface CoursePreview { previewId: string | null; fileName: string; totalRows: number; errorRows: number; canConfirm: boolean; expiresAt: string | null; rows: CourseRow[] }
export interface DocumentJob {
  id: string; revision: number; status: 'QUEUED' | 'RUNNING' | 'RETRY_WAIT' | 'SUCCEEDED' | 'FAILED'
  attempts: number; stale: boolean; errorCode: string | null; errorMessage: string | null
  wordFileId: string | null; pdfFileId: string | null; pages: number | null
}
export interface ReportVersion {
  id: string; number: number; status: string; jobId: string; wordFileId: string; pdfFileId: string
  reviewComment: string | null; submittedAt: string; withdrawnAt: string | null
  reviewedAt?: string | null; reviewerName?: string | null; sourceVersionId?: string | null
  snapshot: { data: { basicInfo: Record<string, string>; reportDate: string; courses: Course[]; plans: Plan[] } }
}
export interface ReportOverview { status: string; revision: number; completion: Record<string, boolean>; missing: string[]; latestVersion: ReportVersion | null; effectiveVersion: ReportVersion | null; latestReviewedVersion: ReportVersion | null; latestJob: DocumentJob | null; progress?: string; editable?: boolean }
export const fileUrl = (id: string, download = false) => `/api/v1/files/${encodeURIComponent(id)}${download ? '?download=true' : ''}`
export const reportApi = {
  overview: () => request<ReportOverview>('/me/opening-report/overview'),
  previewCourses: (file: File) => { const body = new FormData(); body.set('file', file); return request<CoursePreview>(`${draftPath}/courses/preview`, 'POST', body, { timeoutMs: 60_000 }) },
  confirmCourses: (previewId: string, expectedRevision: number) => request<Draft>(`${draftPath}/courses/confirm`, 'POST', { previewId, expectedRevision }),
  uploadSection: (section: string, file: File, expectedRevision: number) => {
    const body = new FormData(); body.set('file', file); body.set('expectedRevision', String(expectedRevision))
    return request<Draft>(`${draftPath}/sections/${section}`, 'PUT', body, { timeoutMs: 120_000 })
  },
  generate: (expectedRevision: number) => request<DocumentJob>(`${draftPath}/document-jobs`, 'POST', { expectedRevision }),
  job: (id: string) => request<DocumentJob>(`/document-jobs/${id}`),
  versions: (page = 0) => request<Page<ReportVersion>>(`/me/opening-report/versions?page=${page}&size=10`),
  version: (id: string) => request<ReportVersion>(`/me/opening-report/versions/${id}`),
  submit: (jobId: string, expectedRevision: number) => request<ReportVersion>(`${draftPath}/submit`, 'POST', { jobId, expectedRevision }),
  withdraw: (id: string) => request<ReportVersion>(`/me/opening-report/versions/${id}/withdraw`, 'POST'),
  template: () => request<FileInfo>('/admin/report-template'),
  uploadTemplate: (file: File) => { const body = new FormData(); body.set('file', file); return request<FileInfo>('/admin/report-template', 'PUT', body, { timeoutMs: 120_000 }) },
}

export type ReviewDecision = 'APPROVED' | 'CHANGES_REQUESTED'
export type TaskState = 'PENDING' | 'PROCESSED' | 'ALL'
export interface AdvisorTask {
  id: string; reviewType: string; studentId: string; studentName: string; studentNumber: string
  versionNumber: number; topic: string; status: string; submittedAt: string; reviewedAt: string | null
}
export interface AdvisorTaskDetail {
  id: string; reviewType: string; studentId: string; studentName: string; studentNumber: string; version: ReportVersion; defenseResult: PublishedResult | null; canDecide: boolean; publishedRounds: DefenseRound[]
}
export type RevisionStatus = 'IMPLEMENTED' | 'PARTIALLY_IMPLEMENTED' | 'NOT_IMPLEMENTED' | 'INSUFFICIENT_EVIDENCE'
export interface RevisionPassage { id: string; version: number; section: string; paragraph: string; text: string }
export interface RevisionRequirement {
  id: string; text: string; baseVersion: number
  origins: { sourceId: string; label: string; quote: string }[]
}
export interface RevisionPair {
  baseVersion: number; targetVersion: number; basePdf: string; targetPdf: string
  changes: { type: string; before: RevisionPassage | null; after: RevisionPassage | null }[]
}
export interface RevisionCheck {
  status: 'DISABLED' | 'UNAVAILABLE' | 'NOT_REQUESTED' | 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'STALE'
  stage: string | null; errorCode: string | null; diff: RevisionPair[] | null; requirements: RevisionRequirement[] | null
  items: { requirement: RevisionRequirement; status: RevisionStatus; reason: string; before: RevisionPassage[]; after: RevisionPassage[] }[] | null
}
export const advisorApi = {
  revisionCheck: (id: string, generate = false) => request<RevisionCheck>(`/advisor/tasks/${encodeURIComponent(id)}/revision-check`, generate ? 'POST' : 'GET'),
  tasks: (state: TaskState, page = 0, studentId?: string) =>
    request<Page<AdvisorTask>>(`/advisor/tasks?${new URLSearchParams({ state, page: String(page), ...(studentId ? { studentId } : {}) })}`),
  task: (id: string) => request<AdvisorTaskDetail>(`/advisor/tasks/${encodeURIComponent(id)}`),
  decide: (id: string, decision: ReviewDecision, comment: string) =>
    request<AdvisorTaskDetail>(`/advisor/tasks/${encodeURIComponent(id)}/decision`, 'POST', { decision, comment }),
}

export interface SiteNotification {
  id: string; kind: string; title: string; summary: string; targetId: string; path: string | null
  occurredAt: string; readAt: string | null
}
export interface NotificationPage extends Page<SiteNotification> { unreadCount: number }
export const notificationApi = {
  list: (page = 0, size = 20) => request<NotificationPage>(`/me/notifications?page=${page}&size=${size}`),
  read: (id: string) => request<void>(`/me/notifications/${encodeURIComponent(id)}/read`, 'PATCH'),
  readAll: () => request<void>('/me/notifications/read-all', 'POST'),
}

export interface AdminStudentProgress {
  studentId: string; studentName: string; studentNumber: string; advisorName: string | null; status: string
  versions: Page<ReportVersion>
  defense: StudentDefenseProgress
  correctionHistory: { roundId: string; previousPublications: PublishedResult[]
    corrections: { actorName: string; reason: string; occurredAt: string }[] }[]
}
export const adminReportProgress = (id: string, page = 0) =>
  request<AdminStudentProgress>(`/admin/students/${encodeURIComponent(id)}/progress?page=${page}`)

export interface DefenseTeacher { id: string; name: string; loginName: string; leader: boolean; enabled: boolean }
export interface DefenseGroup { id: string; name: string; leaderId: string; members: DefenseTeacher[] }
export interface DefenseGroupInput { name: string; leaderId: string; memberIds: string[]; reason?: string }
export interface DefenseSessionSummary { id: string; groupName: string; startsAt: string; endsAt: string; location: string }
export interface DefenseSession extends DefenseSessionSummary {
  groupId: string; bookingOpensAt: string; bookingClosesAt: string; state: string
  capacity: number; assignedCount: number; movedToSessionId: string | null
}
export interface DefenseSessionInput {
  groupId: string; date: string; period: 'MORNING' | 'AFTERNOON'; location: string
  bookingOpensAt: string; bookingClosesAt: string; reason?: string
}
export interface DefenseAssignment {
  id: string; studentId: string; studentName: string; studentNumber: string; roundNumber: number
  state: string; source: 'STUDENT' | 'ADMIN'; createdAt: string; reason: string | null
  replacesId: string | null; cancelledAt: string | null; cancellationReason: string | null
  session: DefenseSessionSummary; roundState: string | null
}
export interface StudentDefenseAssignment {
  id: string; state: string; roundNumber: number; session: DefenseSessionSummary; canCancel: boolean
}
export type DefenseOutcome = 'PASS' | 'PASS_WITH_REVISION' | 'FAIL'
export interface PublishedResult {
  id: string; revision: number; outcome: DefenseOutcome; finalScore: number; groupOpinion: string
  groupName: string; publishedAt: string
  teacherOpinions: { teacherId: string; teacherName: string; leader: boolean; comment: string }[]
}
export interface DefenseRound {
  id: string; number: number; state: string; session: DefenseSessionSummary
  result: PublishedResult | null; cancellationReason: string | null
}
export interface ScoreInput { score: number | null; comment: string }
export interface DefenseScore extends ScoreInput {
  id: string; teacherId: string; state: string; returnReason: string | null; submittedAt: string | null
}
export interface TeacherDefenseRound {
  round: DefenseRound; studentId: string; studentName: string; studentNumber: string
  reportVersionId: string; pdfFileId: string; myScore: DefenseScore | null; leader: boolean
  reviewers: { teacherId: string; teacherName: string; leader: boolean; state: string; score: DefenseScore | null }[]
  finalScorePreview: number | null; canPublish: boolean
}
export type ReportSummaryKey = 'problem' | 'plannedFunctions' | 'completedFunctions' | 'technicalApproach' | 'expectedOutcome'
export interface ReportSummaryPassage { paragraphId: string; section: string; text: string }
export type ReportSummaryCategory = 'problem' | 'coreFunctions' | 'technicalApproach' | 'expectedOutcome'
export interface ReportSummary {
  status: 'DISABLED' | 'NOT_REQUESTED' | 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED'
  items: { key: ReportSummaryKey; text: string; sections: string[]; evidence: ReportSummaryPassage[] }[]
  excerpts: { category: ReportSummaryCategory; passages: ReportSummaryPassage[] }[]
  errorCode: string | null
  evidenceComplete?: boolean
}

export interface StudentDefenseProgress {
  status: string; assignment: StudentDefenseAssignment | null; rounds: DefenseRound[]
}
export interface DefenseManagement {
  serverTime: string; eligibility: string; assignment: StudentDefenseAssignment | null; sessions: DefenseSession[]
}
export interface TeacherDefenseSession {
  session: DefenseSession; teachers: DefenseTeacher[]
  students: { studentId: string; studentName: string; studentNumber: string; roundNumber: number; reportVersionId: string | null; pdfFileId: string | null; roundId: string | null
    roundState: string | null; myScoreState: string | null }[]
}
export interface DefenseOverview {
  students: { status: string; count: number }[]; sessions: { status: string; count: number }[]; pendingAdvisorReviews: number
  teacherWork: { teacherName: string; teacherNumber: string; scheduledSessions: number; pendingScores: number
    submittedScores: number; readyToPublish: number }[]
}

const teacherRoundsPath = '/defense-teacher/rounds'
const defenseGroupsPath = '/admin/defense-groups'
const defenseSessionsPath = '/admin/defense-sessions'
const defenseAssignmentsPath = '/admin/defense-assignments'
export const defenseApi = {
  management: () => request<DefenseManagement>('/me/defense-management'),
  rounds: () => request<DefenseRound[]>('/me/defense-rounds'),
  book: (sessionId: string, requestKey: string) => request<StudentDefenseAssignment>(
    '/me/defense-assignments', 'POST', { sessionId }, { headers: { 'Idempotency-Key': requestKey } },
  ),
  cancel: (id: string) => request<void>(`/me/defense-assignments/${id}`, 'DELETE'),
  teacherSessions: () => request<DefenseSession[]>('/defense-teacher/sessions'),
  teacherSession: (id: string) => request<TeacherDefenseSession>(`/defense-teacher/sessions/${id}`),
  teacherRound: (id: string) => request<TeacherDefenseRound>(`${teacherRoundsPath}/${id}`),
  reportSummary: (id: string) => request<ReportSummary>(`${teacherRoundsPath}/${id}/report-summary`),
  generateReportSummary: (id: string) => request<ReportSummary>(`${teacherRoundsPath}/${id}/report-summary`, 'POST'),
  saveScore: (id: string, body: ScoreInput) => request<DefenseScore>(`${teacherRoundsPath}/${id}/my-score`, 'PUT', body),
  submitScore: (id: string, body: ScoreInput) => request<DefenseScore>(`${teacherRoundsPath}/${id}/my-score/submit`, 'POST', body),
  returnScore: (id: string, scoreId: string, reason: string) =>
    request<TeacherDefenseRound>(`${teacherRoundsPath}/${id}/scores/${scoreId}/return`, 'POST', { reason }),
  publish: (id: string, outcome: DefenseOutcome, groupOpinion: string) =>
    request<TeacherDefenseRound>(`${teacherRoundsPath}/${id}/publish`, 'POST', { outcome, groupOpinion }),
  correct: (id: string, reason: string) => request<DefenseRound>(`/admin/defense-rounds/${id}/correction`, 'POST', { reason }),
  overview: () => request<DefenseOverview>('/admin/overview'),
  groups: () => request<DefenseGroup[]>(defenseGroupsPath),
  saveGroup: (body: DefenseGroupInput, id?: string) =>
    request<DefenseGroup>(id ? `${defenseGroupsPath}/${id}` : defenseGroupsPath, id ? 'PUT' : 'POST', body),
  sessions: () => request<DefenseSession[]>(defenseSessionsPath),
  saveSession: (body: DefenseSessionInput, id?: string) =>
    request<DefenseSession>(id ? `${defenseSessionsPath}/${id}` : defenseSessionsPath, id ? 'PUT' : 'POST', body),
  assignments: (sessionId: string) => request<DefenseAssignment[]>(`${defenseSessionsPath}/${sessionId}/assignments`),
  assign: (studentId: string, sessionId: string, reason: string) =>
    request<DefenseAssignment>(defenseAssignmentsPath, 'POST', { studentId, sessionId, reason }),
  move: (id: string, sessionId: string, reason: string, notifyStudent: boolean) =>
    request<DefenseAssignment>(`${defenseAssignmentsPath}/${id}`, 'PUT', { sessionId, reason, notifyStudent }),
  cancelAssignment: (id: string, reason: string, notifyStudent: boolean) =>
    request<void>(`${defenseAssignmentsPath}/${id}`, 'DELETE', { reason, notifyStudent }),
  postpone: (id: string, body: { reason: string; targetSessionId?: string; schedule?: DefenseSessionInput }) =>
    request<DefenseSession>(`${defenseSessionsPath}/${id}/postpone`, 'POST', body),
  exportUrl: (type: 'students' | 'groups' | 'assignments' | 'progress') => `/api/v1/admin/exports/${type}`,
}

export interface AssistantReply {
  text: string
  rows: string[]
  path: string
  action: { id: string; kind: 'BOOK' | 'CANCEL' } | null
}

export const assistantApi = {
  send: (chatId: string, requestId: string, text: string) =>
    request<AssistantReply>('/assistant/messages', 'POST', { chatId, requestId, text }, { timeoutMs: 55_000 }),
  decide: (chatId: string, actionId: string, confirm: boolean) =>
    request<AssistantReply>('/assistant/decisions', 'POST', { chatId, actionId, confirm }),
}

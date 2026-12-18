export const reportSections = [
  { key: 'rationale', label: '立题依据', requirement: '包括研究目的、意义、国内外研究现状和发展趋势，结合科学研究发展趋势论述科学意义，或结合国民经济和社会发展中迫切需要解决的关键科技问题论述应用前景。附主要参考文献目录。' },
  { key: 'objectives', label: '内容目标', requirement: '说明课题的具体研究内容、研究目标和效果，以及拟解决的关键科学问题。此部分为重点阐述内容。' },
  { key: 'design', label: '方案设计', requirement: '包括研究方法、技术路线、理论分析、计算、实验方法和步骤，以及方案的可行性分析。' },
  { key: 'features', label: '课题特色', requirement: '说明本研究课题可能的创新之处。' },
  { key: 'conditions', label: '基础条件', requirement: '说明与本项目相关的研究工作积累基础，以及已具备的实验条件、尚缺少的实验条件和拟解决途径。' },
] as const
export const reportTabs = [
  { key: 'basic', label: '基本信息' },
  { key: 'courses', label: '已修课程' },
  ...reportSections,
  { key: 'plan', label: '计划表' },
  { key: 'documents', label: '生成与预览' },
  { key: 'versions', label: '提交记录' },
] as const
export type ReportTab = typeof reportTabs[number]['key']
export const reportOverviewPath = '#/opening-report'
export const reportDetailPath = (tab: ReportTab = 'basic') => `${reportOverviewPath}/detail/${tab}`
export const reportStatusLabel = (status: string) => ({ NOT_STARTED: '未创建', DRAFT: '草稿', PENDING_REVIEW: '待指导审核', WITHDRAWN: '已撤回', APPROVED: '已通过', CHANGES_REQUESTED: '待修改' } as Record<string, string>)[status] ?? '状态待更新'
export function parseWorkspaceLocation(hash: string, student: boolean): { page: 'home' | 'report' | 'profile' | 'password'; tab: ReportTab | null } {
  if (hash === '#/profile') return { page: 'profile', tab: null }
  if (hash === '#/password') return { page: 'password', tab: null }
  if (student) {
    const key = hash.startsWith('#/opening-report/detail/') ? hash.slice('#/opening-report/detail/'.length).split('/')[0] : ''
    return { page: 'report', tab: reportTabs.find(tab => tab.key === key)?.key ?? null }
  }
  return { page: 'home', tab: null }
}

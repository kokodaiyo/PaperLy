import { flushPromises, mount } from '@vue/test-utils'
import { expect, it, vi } from 'vitest'
import StudentDefense from './StudentDefense.vue'
import { ApiError, defenseApi, type DefenseSession } from './api'

vi.mock('./api', async importOriginal => ({
  ...await importOriginal<typeof import('./api')>(),
  defenseApi: { management: vi.fn(), rounds: vi.fn(), book: vi.fn() },
}))

it('reuses a timed-out booking key after reopening and creates a new one after a cancelled receipt', async () => {
  const session: DefenseSession = {
    id: 'session-1', groupId: 'group-1', groupName: '答辩一组', location: 'A101',
    startsAt: '2035-01-05T01:00:00Z', endsAt: '2035-01-05T04:00:00Z',
    bookingOpensAt: '2035-01-01T00:00:00Z', bookingClosesAt: '2035-01-02T00:00:00Z',
    state: 'SCHEDULED', capacity: 9, assignedCount: 0, movedToSessionId: null,
  }
  vi.mocked(defenseApi.management).mockResolvedValue({
    serverTime: '2035-01-01T01:00:00Z', eligibility: 'ELIGIBLE', assignment: null, sessions: [session],
  })
  vi.mocked(defenseApi.rounds).mockResolvedValue([])
  const book = vi.mocked(defenseApi.book)
  book.mockRejectedValueOnce(new ApiError(0, { code: 'NETWORK_ERROR', message: '连接超时', details: [], traceId: '' }))
    .mockResolvedValueOnce({ id: 'assignment-1', roundNumber: 1, state: 'CANCELLED', session, canCancel: false })
    .mockResolvedValueOnce({ id: 'assignment-2', roundNumber: 1, state: 'ACTIVE', session, canCancel: true })

  const props = { studentId: 'student-1' }
  let panel = mount(StudentDefense, { props })
  const clickBook = async () => {
    await flushPromises()
    await panel.get('button.primary').trigger('click')
    await flushPromises()
  }
  try {
    await clickBook()
    const key = book.mock.calls[0]?.[1]
    expect(key).toMatch(/^[a-f0-9]{32}$/)
    panel.unmount()

    panel = mount(StudentDefense, { props })
    await clickBook()
    expect(book).toHaveBeenNthCalledWith(2, session.id, key)
    expect(panel.text()).toContain('此前的预约状态已变化')

    await clickBook()
    expect(book.mock.calls[2]?.[1]).not.toBe(key)
    expect(panel.text()).toContain('预约成功。')
  } finally {
    panel.unmount()
    window.sessionStorage.clear()
  }
})

<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { ApiError, assistantApi, errorBody, type AssistantReply, type Role } from './api'

const props = defineProps<{ role: Role }>()
const emit = defineEmits<{ changed: []; navigate: [path: string] }>()
const suggestions = computed(() => ({
  STUDENT: ['我的审核进度和导师意见', '有哪些场次可以预约？', '取消我的答辩预约'],
  TEACHER: ['有哪些报告等我审核？', '查看第一个学生的提交记录', '他落实修改意见了吗？'],
  ADMIN: ['全校开题进度如何？', '各场答辩还有多少名额？'],
})[props.role])
const panel = ref<HTMLDialogElement>()
const input = ref<HTMLTextAreaElement>()
const feed = ref<HTMLElement>()
const question = ref('')
const busy = ref(false)
const error = ref('')
const turns = ref<{ question?: string; reply?: AssistantReply }[]>([])
const action = computed(() => turns.value.at(-1)?.reply?.action)
let chat = ''

function uuid() {
  if (crypto.randomUUID) return crypto.randomUUID()
  // Some campus HTTP deployments only provide getRandomValues.
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6]! & 15) | 64
  bytes[8] = (bytes[8]! & 63) | 128
  return Array.from(bytes, (b, i) => ([4, 6, 8, 10].includes(i) ? '-' : '') + b.toString(16).padStart(2, '0')).join('')
}
function open() {
  panel.value?.showModal()
  input.value?.focus()
  void scroll()
}
defineExpose({ open })

async function scroll() {
  await nextTick()
  if (feed.value) feed.value.scrollTop = feed.value.scrollHeight
}
function reset() {
  chat = ''
  turns.value = []
  question.value = ''
  error.value = ''
  input.value?.focus()
}
async function send(value: string) {
  const text = value.trim()
  if (!text || busy.value || action.value) return
  busy.value = true
  error.value = ''
  question.value = ''
  chat ||= uuid()
  turns.value.push({ question: text })
  void scroll()
  try {
    const reply = await assistantApi.send(chat, uuid(), text)
    turns.value.at(-1)!.reply = reply
  } catch (e) {
    turns.value.pop()
    error.value = errorBody(e).message
    question.value = text
  } finally {
    busy.value = false
    await scroll()
    input.value?.focus()
  }
}
async function decide(confirm: boolean) {
  if (!action.value || busy.value) return
  busy.value = true
  error.value = ''
  try {
    const reply = await assistantApi.decide(chat, action.value.id, confirm)
    turns.value.push({ reply })
    if (confirm) emit('changed')
  } catch (e) {
    error.value = errorBody(e).message
    if (e instanceof ApiError && [403, 404, 409].includes(e.status)) {
      turns.value.at(-1)!.reply!.action = null
      emit('changed')
    } else {
      error.value += ' 可用原按钮重试，或到答辩管理核对结果。'
    }
  } finally {
    busy.value = false
    await scroll()
  }
}
function go(path: string) {
  panel.value?.close()
  emit('navigate', path)
}
function enter(event: KeyboardEvent) {
  if (!event.shiftKey && !event.isComposing) {
    event.preventDefault()
    void send(question.value)
  }
}
</script>

<template>
  <dialog ref="panel" class="assistant" aria-labelledby="assistant-title">
    <div class="bar">
      <h2 id="assistant-title"><span aria-hidden="true">✧</span> AI 助手</h2>
      <button class="text-button" :disabled="busy || !!action" @click="reset">新对话</button>
      <button class="close" aria-label="关闭助手" @click="panel?.close()">×</button>
    </div>
    <div ref="feed" class="feed" role="log" aria-live="polite">
      <div v-if="!turns.length" class="welcome">
        <h3>想查点什么？</h3>
        <p>{{ role === 'STUDENT' ? '预约和取消都需要你点击确认。' : '可用姓名、学号或列表序号查询学生。' }}</p>
        <button v-for="q of suggestions" :key="q" class="example" @click="send(q)">{{ q }} <span>↗</span></button>
      </div>
      <div v-for="(turn, i) of turns" :key="i" class="turn">
        <div v-if="turn.question" class="mine">{{ turn.question }}</div>
        <div v-if="turn.reply" class="result">
          <strong>{{ turn.reply.text }}</strong>
          <ol v-if="turn.reply.rows.length">
            <li v-for="(row, n) of turn.reply.rows" :key="n">{{ row }}</li>
          </ol>
          <button class="text-button" @click="go(turn.reply.path)">打开业务页面 ↗</button>
          <template v-if="action && i === turns.length - 1">
            <p>请核对时间和地点，5 分钟内有效。</p>
            <div class="buttons">
              <button class="button primary" :class="{ danger: action.kind === 'CANCEL' }" :disabled="busy" @click="decide(true)">
                {{ action.kind === 'BOOK' ? '确认预约' : '确认取消预约' }}
              </button>
              <button class="button secondary" :disabled="busy" @click="decide(false)">放弃</button>
            </div>
          </template>
        </div>
      </div>
      <p v-if="busy" role="status">{{ action ? '正在处理…' : '正在查询…' }}</p>
      <p v-if="error" role="alert">{{ error }}</p>
    </div>
    <form @submit.prevent="send(question)">
      <textarea ref="input" v-model="question" aria-label="给助手发消息" maxlength="500" rows="2" :disabled="busy || !!action"
        :placeholder="action ? '请先确认或放弃上方操作' : '输入问题，按回车发送'" @keydown.enter="enter" />
      <button class="button primary" :disabled="busy || !!action || !question.trim()">发送</button>
    </form>
    <small>问题将发送给 AI 服务。请勿输入密码、联系方式或报告正文。</small>
  </dialog>
</template>

<style scoped>
.assistant {
  margin: 0 0 0 auto; padding: 0; width: min(440px, 100vw); max-width: 100vw; height: 100dvh; max-height: 100dvh;
  border: 0; background: #f4f7f5; color: #253a35; box-shadow: -8px 0 40px #17352d14; font-size: 14px;
}
.assistant[open] { display: flex; flex-direction: column; }
.assistant::backdrop { background: #142f2840; }
.bar, .buttons, form { display: flex; align-items: center; gap: 12px; }
.bar { padding: 16px 20px; background: white; border-bottom: 1px solid #dce6df; }
h2, h3 { font-size: 18px; margin: 0 auto 0 0; }
h2 span, .text-button, .example span { color: #25654f; }
.close { border: 0; background: transparent; color: #425e52; font-size: 24px; }
.feed { flex: 1; overflow-y: auto; padding: 20px; overscroll-behavior: contain; overflow-wrap: anywhere; }
.welcome { margin-top: 12%; }
.welcome p, small, .result p { color: #556e64; }
.example, .result { background: white; border: 1px solid #dce6df; border-radius: 14px; padding: 14px 16px; }
.example { width: 100%; color: inherit; text-align: left; margin: 5px 0; }
.example span { float: right; }
.example:hover { border-color: #689c87; }
.mine { margin: 18px 0 12px auto; width: fit-content; max-width: 88%; padding: 10px 15px; border-radius: 14px 14px 2px 14px; background: #26634f; color: white; }
.result { margin-bottom: 12px; }
.result .text-button { display: block; margin-top: 10px; }
ol { padding-left: 22px; margin: 8px 0; }
li { padding: 7px 0; white-space: pre-line; }
li + li { border-top: 1px solid #edf1ee; }
.danger { background: #a04132; }
[role=alert] { color: #923321; }
form { margin: 12px 16px 0; padding: 8px; border: 1px solid #cadcd2; border-radius: 16px; background: white; }
form:focus-within { border-color: #25654f; }
textarea { resize: none; border: none; outline: none; flex: 1; min-width: 0; padding: 5px; color: inherit; background: transparent; }
small { padding: 8px 18px 16px; font-size: 12px; }
</style>

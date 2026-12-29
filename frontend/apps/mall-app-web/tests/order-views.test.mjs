// Run with node --test tests/order-views.test.mjs from mall-app-web. No DOM or HTTP server.
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { setImmediate } from 'node:timers/promises'
import { compileFunction } from 'node:vm'
import ts from 'typescript'
import * as vue from 'vue'
import { compileScript, compileTemplate, parse } from 'vue/compiler-sfc'

const source = path => readFileSync(new URL('../src/' + path, import.meta.url), 'utf8')
const page = (...list) => ({ data: { data: { list, total: list.length } } })

// Compile the real setup scripts with only navigation, dialogs and HTTP replaced.
function view(t, name, api, query = {}) {
  const mounted = []
  const messages = []
  const route = vue.reactive({ query, params: { id: '101' } })
  const mocks = {
    vue: { ...vue, onMounted: fn => mounted.push(fn) },
    'vue-router': { useRoute: () => route, useRouter: () => ({ replace: target => { route.query = target.query } }) },
    vant: { Checkbox: {}, CheckboxGroup: {}, showToast: msg => messages.push(msg), showConfirmDialog: async () => {} },
    '@mall/api-sdk/app': api,
    '@/utils/orderPayment': { payOrder: async () => {} },
  }
  function load(code) {
    const { outputText } = ts.transpileModule(code, {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    })
    const exports = {}
    compileFunction(outputText, ['exports', 'require'])(exports, key => {
      assert.ok(Object.hasOwn(mocks, key), 'Unhandled import ' + key)
      return mocks[key]
    })
    return exports
  }
  if (api.portalOrderApi) mocks['@/utils/orderActions'] = load(source('utils/orderActions.ts'))
  const filename = 'views/' + name + '.vue'
  const { descriptor } = parse(source(filename), { filename })
  const script = compileScript(descriptor, { id: name })
  const scope = vue.effectScope()
  t.after(() => scope.stop())
  const state = scope.run(() => load(script.content).default.setup({}, { expose() {} }))
  function render() {
    const template = compileTemplate({
      source: descriptor.template.content, filename, id: name,
      compilerOptions: { bindingMetadata: script.bindings, expressionPlugins: ['typescript'] },
    })
    assert.deepEqual(template.errors, [])
    return load(template.code).render({}, [], {}, vue.proxyRefs(state))
  }
  return { state, messages, render, mount: () => Promise.all(mounted.map(fn => fn())) }
}

test('a late response cannot unlock or populate a newer order tab', async t => {
  const pending = []
  const { state } = view(t, 'OrderListView', {
    portalOrderApi: { list: args => new Promise(resolve => pending.push({ args, resolve })) },
  }, { status: '0' })
  assert.equal(pending[0].args.status, 0)
  state.selectTab(2)
  await vue.nextTick()
  assert.equal(pending[1].args.status, 2)
  pending[0].resolve(page({ id: 1, status: 0 }))
  await setImmediate()
  assert.equal(state.loading.value, true)
  pending[1].resolve(page({ id: 2, status: 2 }))
  await setImmediate()
  assert.deepEqual(state.list.value.map(order => order.id), [2])
  assert.equal(state.pageNum.value, 2)
})

test('repeated clicks cannot load the same page twice', async t => {
  let calls = 0
  const { state } = view(t, 'OrderListView', {
    portalOrderApi: { list: async () => { calls++; return page() } },
  })
  await state.loadMore()
  await state.loadMore()
  assert.equal(calls, 1)
  assert.equal(state.finished.value, true)
})

test('deletion resets page offsets', async t => {
  const requests = []
  const { state } = view(t, 'OrderListView', {
    portalOrderApi: {
      list: async args => { requests.push(args.pageNum); return page({ id: requests.length, status: 3 }) },
      deleteOrder: async () => {},
    },
  })
  await setImmediate()
  await state.handleAction({ id: 1 }, 'delete')
  assert.deepEqual(requests, [1, 1])
  assert.equal(state.list.value[0].id, 2)
})

test('a deleted order has an empty detail state', async t => {
  const { state, mount } = view(t, 'OrderDetailView', {
    portalOrderApi: { detail: async () => ({ data: { data: null } }) },
  })
  await mount()
  assert.equal(state.order.value, null)
  assert.equal(state.loading.value, false)
  assert.equal(state.loadError.value, '')
})

test('a payment confirmed during cancellation refreshes the order', async t => {
  let paid = false
  const { state, messages, mount } = view(t, 'OrderDetailView', {
    portalOrderApi: {
      detail: async () => ({ data: { data: { status: paid ? 1 : 0, id: 101 } } }),
      cancelUserOrder: async () => { paid = true; throw Error('Already paid') },
    },
  })
  await mount()
  await state.handleAction('cancel')
  assert.equal(state.order.value.status, 1)
  assert.equal(messages.at(-1), 'Already paid')
})

test('a confirmed zero amount order is not labeled unpaid', async t => {
  const data = { status: 1, id: 101, paymentTime: '2026-01-01', payAmount: 0, payType: 0 }
  const { state, mount } = view(t, 'OrderDetailView', {
    portalOrderApi: { detail: async () => ({ data: { data } }) },
  })
  await mount()
  assert.equal(state.payTypeText(0), '零元支付')
})

test('Vant model update followed by click toggles select-all exactly once', async t => {
  const { state, mount, render } = view(t, 'CartView', {
    cartApi: { list: async () => ({ data: { data: [{ id: 1 }, { id: 2 }] } }) },
  })
  await mount()
  function click() {
    const bar = render().children.find(node => node.props?.class === 'cart-bar')
    const checkbox = bar.children.find(node => node.props?.class === 'bar-left').children[0]
    checkbox.props['onUpdate:modelValue'](!checkbox.props.modelValue)
    checkbox.props.onClick?.()
  }
  click()
  assert.deepEqual(state.checkedIds.value, [])
  click()
  assert.deepEqual(state.checkedIds.value, [1, 2])
})

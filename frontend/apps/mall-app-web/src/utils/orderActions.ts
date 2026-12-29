import { portalOrderApi } from '@mall/api-sdk/app'
import { showConfirmDialog, showToast } from 'vant'

const actions = {
  cancel: { title: '确认取消订单？', submit: portalOrderApi.cancelUserOrder, success: '已取消' },
  receive: { title: '确认收货？', submit: portalOrderApi.confirmReceiveOrder, success: '已确认收货' },
  delete: { title: '确认删除订单？', submit: portalOrderApi.deleteOrder, success: '已删除' },
}

export type OrderAction = keyof typeof actions

export async function confirmOrderAction(action: OrderAction, id: number) {
  const { title, submit, success } = actions[action]
  try {
    await showConfirmDialog({ title })
  } catch {
    return 'dismissed'
  }
  try {
    await submit(id)
    showToast(success)
    return 'success'
  } catch (error) {
    showToast((error as Error).message || '订单操作失败，请重试')
    return 'failed'
  }
}

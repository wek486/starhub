export const refundStates:Record<string,string>={
  REQUESTED:'等待店长处理', APPROVED:'已同意，等待线下退款', PAID:'已登记退款，待顾客确认',
  PROCESSING:'退款处理中', REFUNDED:'退款已完成', DISPUTED:'待店长复核', REJECTED:'已驳回',
  WITHDRAWN:'顾客已撤回', CHECK_PAYMENT:'待核对原退款记录',
}

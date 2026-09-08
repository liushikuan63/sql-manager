/**
 * 全局业务常量与字典
 *
 * 设计意图：
 * - 与后端字典一一对应（任务状态 1~8、迁移模式 1~3、建表策略 1~4），
 *   所有页面共享同一份映射，杜绝各页面各自硬编码导致的不一致；
 * - 后端修改状态字典时只需改此文件，全局生效。
 */

// ==================== 数据库类型 ====================

/** 支持的数据库类型清单（下拉选项共用，label 展示名 / value 后端存储名） */
export const DB_TYPE_OPTIONS = [
  { label: 'MySQL', value: 'MYSQL' },
  { label: 'Oracle', value: 'ORACLE' },
  { label: 'PostgreSQL', value: 'POSTGRESQL' },
  { label: '瀚高', value: 'HIGHGO' },
  { label: '达梦', value: 'DAMENG' },
  { label: 'SQL Server', value: 'SQLSERVER' }
]

/** 数据库类型 → 默认端口映射（新增数据源时自动填充） */
export const DB_DEFAULT_PORTS = {
  MYSQL: 3306,
  ORACLE: 1521,
  POSTGRESQL: 5432,
  HIGHGO: 5866,
  DAMENG: 5236,
  SQLSERVER: 1433
}

// ==================== 迁移任务状态（与后端状态字典一致） ====================

/**
 * 任务状态字典：
 * 1=待执行 2=运行中 3=已完成 4=失败 5=已暂停 6=已取消 7=排队中 8=取消中
 */
export const TASK_STATUS = {
  PENDING: 1,
  RUNNING: 2,
  COMPLETED: 3,
  FAILED: 4,
  PAUSED: 5,
  CANCELLED: 6,
  QUEUED: 7,
  CANCELLING: 8
}

/**
 * 任务状态 → 展示文案
 * @param {number} status 状态码（1~8）
 * @returns {string} 中文文案，未知状态返回「未知」
 */
export function taskStatusLabel(status) {
  const map = {
    [TASK_STATUS.PENDING]: '待执行',
    [TASK_STATUS.RUNNING]: '运行中',
    [TASK_STATUS.COMPLETED]: '已完成',
    [TASK_STATUS.FAILED]: '失败',
    [TASK_STATUS.PAUSED]: '已暂停',
    [TASK_STATUS.CANCELLED]: '已取消',
    [TASK_STATUS.QUEUED]: '排队中',
    [TASK_STATUS.CANCELLING]: '取消中'
  }
  return map[status] || '未知'
}

/**
 * 任务状态 → Element Plus el-tag 颜色类型
 * 统一约定：运行中 primary(蓝) / 已完成 success(绿) / 失败 danger(红) /
 *          已暂停·取消中 warning(橙) / 待执行·排队中·已取消 info(灰)
 * @param {number} status 状态码（1~8）
 * @returns {string} el-tag type 取值
 */
export function taskStatusTagType(status) {
  const map = {
    [TASK_STATUS.PENDING]: 'info',
    [TASK_STATUS.RUNNING]: 'primary',
    [TASK_STATUS.COMPLETED]: 'success',
    [TASK_STATUS.FAILED]: 'danger',
    [TASK_STATUS.PAUSED]: 'warning',
    [TASK_STATUS.CANCELLED]: 'info',
    [TASK_STATUS.QUEUED]: 'info',
    [TASK_STATUS.CANCELLING]: 'warning'
  }
  return map[status] || 'info'
}

// ==================== 迁移模式 ====================

/** 迁移模式：1=仅结构 2=仅数据 3=结构+数据 */
export const MIGRATE_MODE_OPTIONS = [
  { label: '仅结构', value: 1 },
  { label: '仅数据', value: 2 },
  { label: '结构+数据', value: 3 }
]

/** 迁移模式 → 展示文案 */
export function migrateModeLabel(mode) {
  const map = { 1: '仅结构', 2: '仅数据', 3: '结构+数据' }
  return map[mode] || '-'
}

// ==================== 建表策略 ====================

/** 建表策略：1=自动建表 2=覆盖建表 3=跳过建表 4=仅当不存在时建表 */
export const CREATE_TABLE_STRATEGY_OPTIONS = [
  { label: '自动建表', value: 1 },
  { label: '覆盖建表', value: 2 },
  { label: '跳过建表', value: 3 },
  { label: '仅当不存在时建表', value: 4 }
]

/**
 * 建表策略 → 展示文案
 * 存量项目未设置建表策略(NULL)时，默认行为等同自动建表(1)
 * @param {number|null} strategy 策略码（1~4），可为空
 */
export function createTableStrategyLabel(strategy) {
  const map = {
    1: '自动建表',
    2: '覆盖建表',
    3: '跳过建表',
    4: '仅当不存在时建表'
  }
  return map[strategy] || '自动建表'
}

// ==================== 冲突策略 ====================

/** DDL 冲突策略：1=跳过 2=覆盖 3=报错 */
export const CONFLICT_STRATEGY_OPTIONS = [
  { label: '跳过', value: 1 },
  { label: '覆盖', value: 2 },
  { label: '报错', value: 3 }
]

// ==================== 失败原因智能诊断（对标阿里云 DTS 失败分类） ====================

/**
 * 迁移失败原因自动分类与修复建议
 * 分类口径与需求文档 v3.7「失败任务自动重试闭环」的四类划分一致：
 * 断点异常(40006/40007) / 连接超时 / 数据类型转换 / 表结构 DDL。
 *
 * @param {string} lastError 任务 last_error 原始文本（可为空）
 * @returns {{ category: string, advice: string }} 分类名与修复建议；无法归类时两个字段均为空串
 */
export function classifyMigrationError(lastError) {
  const text = String(lastError || '')
  const has = (...kws) => kws.some(k => text.includes(k))

  // ① 断点异常：错误码 40006(断点异常)/40007(迁移数据不完整) 或断点关键词（最先判定，避免被"目标表已存在数据"等词误归入 DDL 类）
  if (text.includes('40006') || text.includes('40007') || has('断点', '不兼容', '续传位点')) {
    return {
      category: '断点异常',
      advice: '将项目建表策略改为「覆盖建表」，对该任务先重试再启动：DDL 阶段会 DROP 重建目标表并同步清除断点，从零完整迁移。'
    }
  }
  // ② 连接/超时类：网络不可达、监听未启动、会话超时等
  if (has('连接', '超时', 'timed out', 'timedout', 'timeout', 'Timeout',
    'Communications link', 'connection refused', 'Connection refused',
    '拒绝连接', 'ORA-12170', 'ORA-12541', 'ORA-03113', 'ORA-03114', 'socket', '未知主机')) {
    return {
      category: '连接/超时',
      advice: '检查源/目标库的网络连通性、监听状态与账号锁定情况；恢复后直接重试即可，任务支持断点续传，无需清空已迁数据。'
    }
  }
  // ③ 数据/类型转换类：脏数据、精度溢出、字符集、日期格式等行级转换错误
  if (has('类型', '转换', '无效的', '无效 UTF8', '字符集', 'ORA-01861', 'ORA-01722',
    'ORA-01401', 'ORA-12899', '数值溢出', 'BLOB', 'CLOB', 'precision', '超出范围', 'beyond')) {
    return {
      category: '数据/类型',
      advice: '多为源端脏数据或映射偏差：按日志定位失败行核对数据，必要时在「类型映射」页调整对应规则后重试。'
    }
  }
  // ④ 表结构/DDL 类：对象已存在/不存在、语法、权限、约束冲突
  if (has('已存在', '不存在', 'not exists', 'does not exist', 'ORA-00942', 'ORA-01031',
    'duplicate', '重复表', 'DDL', 'syntax', '语法', '权限不足', 'constraint', '约束', '唯一键')) {
    return {
      category: '表结构/DDL',
      advice: '检查目标表是否被手工变更或有历史残留；确认后可改用覆盖建表策略重建目标表结构再执行迁移。'
    }
  }
  return { category: '', advice: '' }
}

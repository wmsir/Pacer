import test from 'node:test'
import assert from 'node:assert/strict'
import {
  STEP_UP_HEADER,
  STEP_UP_REQUIRED_CODE,
  getStepUpActionLabel,
  hasGlobalStepUpHandler,
  inferStepUpActionFromUrl,
  registerGlobalStepUpHandler,
  requestGlobalStepUpToken,
  unregisterGlobalStepUpHandler,
  type StepUpRequestContext
} from '../src/utils/stepUpBus.ts'
import {
  base64UrlToBuffer,
  bufferToBase64Url,
  isValidBase64Url,
  isWebAuthnSupported
} from '../src/utils/webauthnPasskey.ts'
import {
  cleanApplicantName,
  formatTimeShort,
  getAvatarInitial,
  getLogItemType,
  getOperationTypeLabel,
  getStatusLabel,
  getStatusType,
  getTicketTypeLabel,
  useTicketFormatters
} from '../src/composables/useTicketFormatters.ts'

test('inferStepUpActionFromUrl maps all 8 high-risk backend routes and targetRefs accurately', () => {
  assert.equal(STEP_UP_HEADER, 'X-Pacer-Step-Up')
  assert.equal(STEP_UP_REQUIRED_CODE, 'A0428')

  assert.deepEqual(
    inferStepUpActionFromUrl('/pacer/api/v1/instance/12/sessions/9876/kill?force=true', 'POST'),
    {
      actionCode: 'SESSION_KILL',
      actionLabel: getStepUpActionLabel('SESSION_KILL'),
      targetRef: '12:9876'
    }
  )

  assert.deepEqual(inferStepUpActionFromUrl('/v1/instance/save', 'POST'), {
    actionCode: 'PROD_INSTANCE_CHANGE',
    actionLabel: getStepUpActionLabel('PROD_INSTANCE_CHANGE'),
    targetRef: ''
  })

  assert.deepEqual(inferStepUpActionFromUrl('/api/v1/instance/45/toggle-status', 'POST'), {
    actionCode: 'PROD_INSTANCE_CHANGE',
    actionLabel: getStepUpActionLabel('PROD_INSTANCE_CHANGE'),
    targetRef: '45'
  })

  assert.deepEqual(inferStepUpActionFromUrl('/v1/ticket/808/approve', 'POST'), {
    actionCode: 'DANGEROUS_DDL',
    actionLabel: getStepUpActionLabel('DANGEROUS_DDL'),
    targetRef: '808'
  })

  assert.deepEqual(inferStepUpActionFromUrl('/v1/ticket/808/execute-now', 'POST'), {
    actionCode: 'DANGEROUS_DDL',
    actionLabel: getStepUpActionLabel('DANGEROUS_DDL'),
    targetRef: '808'
  })

  assert.deepEqual(inferStepUpActionFromUrl('/v1/masking-rule/save', 'POST'), {
    actionCode: 'MASKING_RULE_CHANGE',
    actionLabel: getStepUpActionLabel('MASKING_RULE_CHANGE'),
    targetRef: 'batch'
  })

  assert.deepEqual(inferStepUpActionFromUrl('/v1/masking-rule/33', 'DELETE'), {
    actionCode: 'MASKING_RULE_CHANGE',
    actionLabel: getStepUpActionLabel('MASKING_RULE_CHANGE'),
    targetRef: '33'
  })

  assert.deepEqual(inferStepUpActionFromUrl('/v1/data-export/77/download', 'GET'), {
    actionCode: 'EXPORT_DOWNLOAD',
    actionLabel: getStepUpActionLabel('EXPORT_DOWNLOAD'),
    targetRef: '77'
  })

  assert.deepEqual(inferStepUpActionFromUrl('/v1/openapi-keys', 'POST'), {
    actionCode: 'OPENAPI_KEY_MANAGE',
    actionLabel: getStepUpActionLabel('OPENAPI_KEY_MANAGE'),
    targetRef: 'create'
  })

  assert.deepEqual(inferStepUpActionFromUrl('/v1/openapi-keys/19/rotate', 'POST'), {
    actionCode: 'OPENAPI_KEY_MANAGE',
    actionLabel: getStepUpActionLabel('OPENAPI_KEY_MANAGE'),
    targetRef: '19'
  })

  assert.deepEqual(inferStepUpActionFromUrl('/v1/compliance/kms/rotate', 'POST'), {
    actionCode: 'KMS_ROTATE',
    actionLabel: getStepUpActionLabel('KMS_ROTATE'),
    targetRef: 'kms-key-ring'
  })

  assert.deepEqual(inferStepUpActionFromUrl('/v1/compliance/triad/config', 'PUT'), {
    actionCode: 'TRIAD_CONFIG_CHANGE',
    actionLabel: getStepUpActionLabel('TRIAD_CONFIG_CHANGE'),
    targetRef: ''
  })
})

test('stepUpBus deduplicates identical concurrent requests, serializes distinct ones, and recovers from rejection', async () => {
  unregisterGlobalStepUpHandler()
  assert.equal(hasGlobalStepUpHandler(), false)

  await assert.rejects(
    () =>
      requestGlobalStepUpToken({
        actionCode: 'KMS_ROTATE',
        actionLabel: '轮换密钥',
        targetRef: 'kms-key-ring'
      }),
    /尚未就绪/
  )

  const seenOrder: string[] = []
  let activeCalls = 0
  let maxConcurrent = 0

  const handler = async (req: StepUpRequestContext): Promise<string> => {
    activeCalls += 1
    maxConcurrent = Math.max(maxConcurrent, activeCalls)
    seenOrder.push(`${req.actionCode}:${req.targetRef}`)
    await new Promise(resolve => setTimeout(resolve, 15))
    activeCalls -= 1
    if (req.actionCode === 'SESSION_KILL') {
      throw new Error('用户取消核验')
    }
    return `tok_${req.actionCode}_${req.targetRef || 'global'}`
  }

  registerGlobalStepUpHandler(handler)
  assert.equal(hasGlobalStepUpHandler(), true)

  try {
    // 1. Two identical concurrent KMS_ROTATE calls should invoke handler only once and share token
    const p1 = requestGlobalStepUpToken({
      actionCode: 'KMS_ROTATE',
      actionLabel: '全库密钥信封无感轮换',
      targetRef: 'kms-key-ring'
    })
    const p2 = requestGlobalStepUpToken({
      actionCode: 'KMS_ROTATE',
      actionLabel: '全库密钥信封无感轮换',
      targetRef: 'kms-key-ring'
    })
    // 2. Distinct SESSION_KILL queued behind KMS_ROTATE (rejects)
    const p3 = requestGlobalStepUpToken({
      actionCode: 'SESSION_KILL',
      actionLabel: '强杀会话',
      targetRef: '5:100'
    })
    // 3. Distinct EXPORT_DOWNLOAD queued after SESSION_KILL (must still succeed after p3 rejects!)
    const p4 = requestGlobalStepUpToken({
      actionCode: 'EXPORT_DOWNLOAD',
      actionLabel: '下载导出',
      targetRef: '99'
    })

    const [t1, t2] = await Promise.all([p1, p2])
    assert.equal(t1, 'tok_KMS_ROTATE_kms-key-ring')
    assert.equal(t2, 'tok_KMS_ROTATE_kms-key-ring')

    await assert.rejects(() => p3, /用户取消核验/)
    const t4 = await p4
    assert.equal(t4, 'tok_EXPORT_DOWNLOAD_99')

    assert.equal(maxConcurrent, 1)
    assert.deepEqual(seenOrder, [
      'KMS_ROTATE:kms-key-ring',
      'SESSION_KILL:5:100',
      'EXPORT_DOWNLOAD:99'
    ])
  } finally {
    unregisterGlobalStepUpHandler(handler)
    assert.equal(hasGlobalStepUpHandler(), false)
  }
})

test('webauthnPasskey Base64URL helpers roundtrip arbitrary bytes and validate unpadded strings', () => {
  assert.equal(isWebAuthnSupported(), false)

  // Empty buffer roundtrip
  const emptyB64 = bufferToBase64Url(new Uint8Array(0))
  assert.equal(emptyB64, '')
  assert.equal(new Uint8Array(base64UrlToBuffer('')).length, 0)

  // All 256 byte values (guarantees '+'/'/' are encoded as '-'/'_' with zero '=' padding)
  const fullSpectrum = new Uint8Array(256)
  for (let i = 0; i < 256; i += 1) {
    fullSpectrum[i] = i
  }
  const encoded = bufferToBase64Url(fullSpectrum)
  assert.ok(encoded.includes('-'))
  assert.ok(encoded.includes('_'))
  assert.equal(encoded.includes('+'), false)
  assert.equal(encoded.includes('/'), false)
  assert.equal(encoded.includes('='), false)
  assert.equal(isValidBase64Url(encoded), true)

  const decoded = new Uint8Array(base64UrlToBuffer(encoded))
  assert.deepEqual(Array.from(decoded), Array.from(fullSpectrum))

  // Odd lengths (mod 3 === 1 and mod 3 === 2) + Uint8Array subarray with non-zero byteOffset
  for (const len of [1, 2, 3, 4, 31, 32, 33, 65]) {
    const raw = new Uint8Array(len + 4)
    for (let i = 0; i < raw.length; i += 1) {
      raw[i] = (i * 37 + 13) & 0xff
    }
    const slice = raw.subarray(2, 2 + len)
    const b64 = bufferToBase64Url(slice)
    assert.equal(isValidBase64Url(b64), true)
    const rt = new Uint8Array(base64UrlToBuffer(b64))
    assert.deepEqual(Array.from(rt), Array.from(slice))
  }

  // Strict unpadded Base64URL validation checks
  assert.equal(isValidBase64Url(''), false)
  assert.equal(isValidBase64Url('abc='), false)
  assert.equal(isValidBase64Url('a+b/c'), false)
  assert.equal(isValidBase64Url('a'), false) // length % 4 === 1 is invalid Base64URL
  assert.equal(isValidBase64Url('dGVzdC1jcmVkLTE'), true)
})

test('useTicketFormatters produces consistent labels, tag types, times, and applicant initials', () => {
  const fmt = useTicketFormatters()
  assert.equal(fmt.getTicketTypeLabel('SQL_AUDIT'), 'SQL 变更审核')
  assert.equal(getTicketTypeLabel('DDL_CHANGE'), 'DDL 结构变更')
  assert.equal(getTicketTypeLabel('DATA_RECOVERY'), '应急数据恢复')
  assert.equal(getTicketTypeLabel(''), 'SQL 变更审核')

  assert.equal(getStatusType('EXECUTED'), 'success')
  assert.equal(getStatusType('APPROVED'), 'primary')
  assert.equal(getStatusType('WAITING_EXECUTION'), 'warning')
  assert.equal(getStatusType('REJECTED'), 'danger')
  assert.equal(getStatusType('TERMINATED'), 'info')

  assert.equal(getStatusLabel('AUDITING'), '审批中')
  assert.equal(getStatusLabel('MANUAL_PROCESSING'), '转DBA工具执行中')
  assert.equal(getStatusLabel(null), '-')

  assert.equal(getOperationTypeLabel('ENGINE_EXECUTE'), '流式引擎执行')
  assert.equal(getOperationTypeLabel('DBA_FEEDBACK'), 'DBA反馈结果')
  assert.equal(getLogItemType('SUBMIT'), 'primary')
  assert.equal(getLogItemType('ARCHIVE'), 'success')
  assert.equal(getLogItemType('REJECT'), 'danger')
  assert.equal(getLogItemType('SCHEDULED'), 'warning')
  assert.equal(getLogItemType('UNKNOWN'), 'info')

  assert.equal(formatTimeShort('2026-12-25 14:35:09'), '14:35:09')
  assert.equal(formatTimeShort('2026-12-25T15:22:41.123Z'), '15:22:41')
  assert.equal(formatTimeShort(''), '')

  assert.equal(cleanApplicantName('张三（研发部）'), '张三')
  assert.equal(cleanApplicantName('李四 (lisi)'), '李四')
  assert.equal(cleanApplicantName(''), '系统')
  assert.equal(getAvatarInitial('王五(wangwu)'), '王')
  assert.equal(getAvatarInitial(undefined), '系')
})

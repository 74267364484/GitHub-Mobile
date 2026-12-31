import { useEffect, useRef, useState } from 'react'
import type React from 'react'
import { useApp } from '../state/AppState'
import { Octicon } from '../components/Octicon'
import { HostDialog } from '../components/HostCard'
import { Button, Spinner } from '../components/ui'
import { hostSummary } from '../lib/hosts'
import { openGithubPage } from '../lib/deeplink'
import { copyText } from '../lib/clipboard'
import {
  DEFAULT_DEVICE_CLIENT_ID,
  deviceErrorMessage,
  deviceLoginHelpUrl,
  getDeviceClientId,
  requestDeviceCode,
  requestDeviceToken,
  setDeviceClientId,
} from '../lib/deviceAuth'
import type { DeviceCodeResponse } from '../lib/native'

export function AuthLoading() {
  return (
    <div className="auth-page auth-loading-page">
      <div className="auth-loading">
        <span className="auth-loading-logo"><Octicon name="mark-github" size={56} /></span>
        <div className="auth-loading-brand">GitHub Mobile</div>
        <div className="auth-loading-spinner"><Spinner size={22} /></div>
        <div className="auth-loading-text">正在加载 GitHub Mobile…</div>
      </div>
    </div>
  )
}

export function AuthPage() {
  const { connectToken, enterDemo, fatal, host, theme, setTheme, reload, showToast } = useApp()
  const [token, setToken] = useState('')
  const [show, setShow] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [demoLoading, setDemoLoading] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [hostOpen, setHostOpen] = useState(false)

  const [clientId, setClientId] = useState(getDeviceClientId())
  const [device, setDevice] = useState<DeviceCodeResponse | null>(null)
  const [deviceBusy, setDeviceBusy] = useState(false)
  const [deviceError, setDeviceError] = useState<string | null>(null)
  const [showToken, setShowToken] = useState(false)
  const timer = useRef<number | null>(null)
  // Every start of the device flow gets its own generation, so cancelling and
  // starting again can never leave two polling loops running.
  const generation = useRef(0)

  useEffect(() => () => {
    generation.current += 1
    if (timer.current) window.clearTimeout(timer.current)
  }, [])

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!token.trim() || submitting) return
    setError(null)
    setSubmitting(true)
    try {
      await connectToken(token)
    } catch (err) {
      const msg = err instanceof Error ? err.message : '登录失败'
      setError(msg.includes('Bad credentials') ? 'Token 无效或已过期，请重新创建。' : msg)
    } finally {
      setSubmitting(false)
    }
  }

  const demo = async () => {
    setDemoLoading(true)
    setError(null)
    try {
      await enterDemo()
    } catch (e) {
      setError(e instanceof Error ? e.message : '演示加载失败')
      setDemoLoading(false)
    }
  }

  const stopPolling = () => {
    generation.current += 1
    if (timer.current) window.clearTimeout(timer.current)
    timer.current = null
  }

  const poll = async (code: DeviceCodeResponse, interval: number, gen: number) => {
    if (gen !== generation.current) return
    try {
      const result = await requestDeviceToken(clientId, code.device_code)
      if (gen !== generation.current) return
      if (result.access_token) {
        stopPolling()
        setDevice(null)
        setDeviceBusy(false)
        await connectToken(result.access_token)
        return
      }
      if (result.error === 'authorization_pending') {
        timer.current = window.setTimeout(() => poll(code, interval, gen), interval * 1000)
        return
      }
      if (result.error === 'slow_down') {
        const next = (result.interval || interval + 5)
        timer.current = window.setTimeout(() => poll(code, next, gen), next * 1000)
        return
      }
      if (result.error === 'expired_token' || result.error === 'access_denied') {
        setDeviceError(result.error_description || '授权已过期或被拒绝，请重新发起。')
        setDevice(null)
        setDeviceBusy(false)
        return
      }
      if (result.error) {
        setDeviceError(deviceErrorMessage(result.error_description || result.error))
        setDevice(null)
        setDeviceBusy(false)
        return
      }
      timer.current = window.setTimeout(() => poll(code, interval, gen), interval * 1000)
    } catch (e) {
      if (gen !== generation.current) return
      setDeviceError(e instanceof Error ? e.message : '设备授权轮询失败')
      setDeviceBusy(false)
      setDevice(null)
    }
  }

  const startDeviceLogin = async () => {
    const id = clientId.trim()
    if (!id) {
      setDeviceError('请先填写你的 GitHub OAuth App Client ID，并启用 Device Flow。')
      return
    }
    setDeviceClientId(id)
    setDeviceError(null)
    setDeviceBusy(true)
    stopPolling()
    const gen = generation.current
    try {
      const code = await requestDeviceCode(id)
      if (gen !== generation.current) return
      setDevice(code)
      openGithubPage(code.verification_uri || 'https://github.com/login/device')
      void poll(code, Math.max(5, code.interval || 5), gen)
    } catch (e) {
      if (gen !== generation.current) return
      const raw = e instanceof Error ? e.message : '无法发起 GitHub 账号登录'
      setDeviceError(deviceErrorMessage(raw))
      setDeviceBusy(false)
    }
  }

  const cancelDevice = () => {
    stopPolling()
    setDevice(null)
    setDeviceBusy(false)
  }

  return (
    <div className="auth-page">
      <header className="auth-top">
        <div className="auth-brand">
          <span className="auth-brand-mark"><Octicon name="mark-github" size={34} /></span>
          <span className="auth-brand-name">GitHub Mobile</span>
          <span className="auth-brand-cn">非官方客户端</span>
        </div>
        <div className="auth-theme" role="group" aria-label="主题">
          <button className={`auth-theme-btn ${theme === 'light' ? 'active' : ''}`} onClick={() => setTheme('light')} title="浅色">
            <Octicon name="sun" size={16} />
          </button>
          <button className={`auth-theme-btn ${theme === 'dark' ? 'active' : ''}`} onClick={() => setTheme('dark')} title="深色">
            <Octicon name="moon" size={16} />
          </button>
          <button className={`auth-theme-btn ${theme === 'auto' ? 'active' : ''}`} onClick={() => setTheme('auto')} title="跟随系统">
            <Octicon name="device-desktop" size={16} />
          </button>
        </div>
      </header>

      <main className="auth-main">
        <div className="auth-card">
          <div className="auth-logo"><Octicon name="mark-github" size={48} /></div>
          <h1>登录到 GitHub Mobile</h1>
          <p className="auth-sub">
            推荐使用 GitHub 账号登录：在 GitHub 官方页面输入邮箱/用户名、密码与两步验证，应用只接收授权令牌，不接触密码。
          </p>

          {fatal && (
            <div className="flash flash-error auth-alert">
              <Octicon name="alert" size={16} />
              <span>{fatal}</span>
              <button className="auth-alert-action" onClick={() => reload()}>重试</button>
            </div>
          )}

          <div className="auth-device card">
            <div className="auth-device-head">
              <strong><Octicon name="shield-check" size={16} /> GitHub 账号登录（邮箱 / 两步验证）</strong>
              <span>OAuth Device Flow · 不需要 client_secret</span>
            </div>

            {!device && (
              <>
                <label className="settings-label" htmlFor="device-client-id">OAuth App Client ID</label>
                <input
                  id="device-client-id"
                  className="form-input"
                  placeholder="例如 Ov23li… 或 Iv1.…"
                  value={clientId}
                  onChange={(e) => setClientId(e.target.value)}
                  autoComplete="off"
                  spellCheck={false}
                  disabled={deviceBusy}
                />
                <p className="form-hint">
                  已内置本应用的 Client ID，直接点下面的按钮登录即可；只有想换成自己的 OAuth App 时才需要改这里（须勾选 Enable Device Flow）。
                  {clientId.trim() !== DEFAULT_DEVICE_CLIENT_ID && (
                    <button
                      className="auth-help-link inline"
                      onClick={() => { setClientId(DEFAULT_DEVICE_CLIENT_ID); setDeviceClientId(DEFAULT_DEVICE_CLIENT_ID) }}
                    >
                      恢复内置 Client ID
                    </button>
                  )}
                  <button className="auth-help-link inline" onClick={() => openGithubPage(deviceLoginHelpUrl())}>创建 OAuth App</button>
                </p>
                {deviceError && <div className="form-error">{deviceError}</div>}
                <Button variant="primary" className="auth-submit" onClick={startDeviceLogin} disabled={deviceBusy || !clientId.trim()}>
                  {deviceBusy ? <><Spinner size={14} /> 正在发起授权…</> : <><Octicon name="mark-github" size={16} /> 使用 GitHub 账号登录</>}
                </Button>
              </>
            )}

            {device && (
              <div className="auth-device-code">
                <p>在打开的 GitHub 页面中输入以下设备码：</p>
                <div className="auth-device-usercode">
                  <code>{device.user_code}</code>
                  <Button size="sm" icon="copy" onClick={async () => { await copyText(device.user_code); showToast('设备码已复制', 'success') }}>复制</Button>
                </div>
                <div className="auth-device-actions">
                  <Button size="sm" onClick={() => openGithubPage(device.verification_uri)}>重新打开授权页</Button>
                  <Button size="sm" variant="danger" onClick={cancelDevice}>取消</Button>
                </div>
                <p className="form-hint"><Spinner size={12} /> 等待你在 GitHub 页面完成邮箱/密码/两步验证…</p>
                {deviceError && <div className="form-error">{deviceError}</div>}
              </div>
            )}
          </div>

          <div className="auth-divider"><span>或</span></div>

          <Button className="auth-demo" onClick={demo} disabled={demoLoading}>
            {demoLoading ? <><Spinner size={14} /> 正在进入演示…</> : <><Octicon name="telescope" size={16} /> 浏览演示（公开数据）</>}
          </Button>

          <button className="auth-help-link auth-token-toggle" onClick={() => setShowToken((v) => !v)}>
            {showToken ? '收起令牌登录' : '高级：使用个人访问令牌（Token）登录'} <Octicon name={showToken ? 'arrow-up' : 'arrow-down'} size={12} />
          </button>

          {showToken && (
            <form onSubmit={submit} className="auth-form">
              <label htmlFor="auth-token">GitHub 令牌（Token）</label>
              <div className="auth-token-wrap">
                <Octicon name="key" size={16} className="auth-token-icon" />
                <input
                  id="auth-token"
                  type={show ? 'text' : 'password'}
                  placeholder="ghp_… / github_pat_…"
                  value={token}
                  onChange={(e) => setToken(e.target.value)}
                  autoComplete="off"
                  spellCheck={false}
                  disabled={submitting}
                />
                <button
                  type="button"
                  className="auth-eye"
                  onClick={() => setShow((v) => !v)}
                  aria-label={show ? '隐藏 Token' : '显示 Token'}
                >
                  <Octicon name={show ? 'eye-closed' : 'eye'} size={16} />
                </button>
              </div>
              {error && <div className="form-error">{error}</div>}
              <Button type="submit" variant="primary" className="auth-submit" disabled={submitting || !token.trim()}>
                {submitting ? <><Spinner size={14} /> 正在登录…</> : '登录'}
              </Button>
            </form>
          )}

          <div className="auth-host">
            <div className="auth-host-main">
              <span className="auth-host-icon"><Octicon name="broadcast" size={14} /></span>
              <div>
                <div className="auth-host-title">Host 映射已开启</div>
                <div className="auth-host-sub">{hostSummary(host)}</div>
              </div>
            </div>
            <button className="auth-host-manage" onClick={() => setHostOpen(true)}>管理</button>
          </div>

          <div className="auth-security">
            <span><Octicon name="shield-check" size={14} /> 密码只在 GitHub 官方页面输入</span>
            <span><Octicon name="lock" size={14} /> 授权令牌保存在本机 Keystore</span>
            <span><Octicon name="info" size={14} /> 第三方客户端不能直接调用 GitHub 密码 API</span>
          </div>
        </div>

        <div className="auth-foot">
          <span>GitHub Mobile v7.2.3</span>
          <span>·</span>
          <span>与 GitHub, Inc. 无隶属关系</span>
        </div>
      </main>

      {hostOpen && <HostDialog onClose={() => setHostOpen(false)} />}
    </div>
  )
}

import { useState } from 'react'
import type { Release, Repository } from '../types'
import { useApi } from '../lib/hooks'
import { Octicon } from '../components/Octicon'
import { Avatar } from '../components/Avatar'
import { Markdown } from '../components/Markdown'
import { NewReleaseDialog } from '../components/WriteDialogs'
import { Button, ButtonLink, EmptyState, Skeleton } from '../components/ui'
import { formatBytes, formatDate, timeAgo } from '../lib/format'
import { startDownload } from '../lib/downloads'
import { copyText } from '../lib/clipboard'
import { useApp } from '../state/AppState'
import { navigate } from '../lib/router'

export function ReleasesPage({ repo, owner, repoName }: { repo: Repository; owner: string; repoName: string }) {
  const full = `${owner}/${repoName}`
  const state = useApi<Release[]>(`/repos/${full}/releases?per_page=30`)
  const releases = state.data || []
  const { config, showToast } = useApp()
  const [createOpen, setCreateOpen] = useState(false)

  const openCreate = () => {
    if (!config?.hasToken) {
      showToast('登录 GitHub 后才能创建发行版', 'info')
      navigate('/settings')
      return
    }
    setCreateOpen(true)
  }

  return (
    <div className="releases-page">
      <div className="releases-head">
        <div>
          <h2>发行版</h2>
          <p>发行版是可部署的项目版本，包含说明和可下载的资源。</p>
        </div>
        <Button variant="primary" size="sm" icon="tag" onClick={openCreate}>
          起草新发行版
        </Button>
      </div>

      {state.loading && (
        <div className="card pad"><Skeleton height={120} /><Skeleton height={120} /></div>
      )}

      {!state.loading && state.error && (
        <div className="card blankslate-wrap">
          <EmptyState icon="alert" title="无法加载发行版">
            <p>{state.error.message}</p>
            {/rate limit|限流|403/i.test(state.error.message) && (
              <ButtonLink href="#/settings" icon="key" variant="primary">
                登录 GitHub 后继续
              </ButtonLink>
            )}
          </EmptyState>
        </div>
      )}

      {!state.loading && releases.map((r, i) => (
        <ReleaseCard
          key={r.id}
          release={r}
          latest={i === 0}
          full={full}
          repoName={repoName}
          defaultBranch={repo.default_branch}
        />
      ))}

      {!state.loading && releases.length === 0 && (
        <div className="card blankslate-wrap">
          <div className="blankslate">
            <span className="blankslate-icon"><Octicon name="tag" size={24} /></span>
            <h3>这里还没有发行版</h3>
            <p>创建发行版，打包软件、发行说明和二进制文件，供其他人使用。</p>
            <Button variant="primary" icon="plus" onClick={openCreate}>
              创建新发行版
            </Button>
          </div>
        </div>
      )}

      {createOpen && (
        <NewReleaseDialog
          repo={full}
          defaultBranch={repo.default_branch}
          onClose={() => setCreateOpen(false)}
          onCreated={() => {
            setCreateOpen(false)
            state.reload()
            showToast('发行版已发布', 'success')
          }}
        />
      )}
    </div>
  )
}

function ReleaseCard({
  release: r, latest, full, repoName, defaultBranch,
}: {
  release: Release
  latest: boolean
  full: string
  repoName: string
  defaultBranch: string
}) {
  const [expanded, setExpanded] = useState(false)
  const { showToast } = useApp()
  const assetsId = `release-${r.id}-assets`
  const scrollToDownloads = () => {
    document.getElementById(assetsId)?.scrollIntoView({ behavior: 'smooth', block: 'center' })
  }

  return (
    <div className="release-card card">
      <div className="release-card-head">
        <div className="release-card-title">
          <Octicon name="tag" size={16} />
          <button className="release-tag-link" onClick={scrollToDownloads} title="跳到下载">
            {r.tag_name}
          </button>
          {latest && !r.draft && <span className="latest-badge">最新</span>}
          {r.prerelease && <span className="pre-badge">预发行</span>}
          {r.draft && <span className="draft-badge">草稿</span>}
        </div>
        <button
          className="release-external"
          title="复制发行版链接"
          aria-label="复制发行版链接"
          onClick={async () => {
            await copyText(r.html_url)
            showToast('发行版链接已复制', 'success')
          }}
        >
          <Octicon name="link" size={16} />
        </button>
      </div>
      <div className="release-card-meta">
        {r.author && (
          <>
            <Avatar user={r.author} size={20} />
            <a href={`#/user/${r.author.login}`}>{r.author.login}</a>
            {' '}发布了此版本 {timeAgo(r.published_at || r.created_at)}
          </>
        )}
        {!r.author && <>发布于 {formatDate(r.published_at || r.created_at)}</>}
      </div>

      <div className="release-downloads" id={assetsId}>
        {r.assets.length > 0 && (
          <div className="release-downloads-block">
            <div className="release-downloads-label">资源 {r.assets.length}</div>
            {r.assets.map((a) => (
              <div className="release-asset" key={a.id}>
                <Octicon name="package" size={16} />
                <span className="release-asset-name">{a.name}</span>
                <span className="release-asset-meta">{formatBytes(a.size)} · {a.download_count.toLocaleString()} 次下载</span>
                <button
                  className="btn btn-sm btn-primary"
                  onClick={() => startDownload({ kind: 'release-asset', repo: full, assetId: a.id, url: a.browser_download_url, filename: a.name })}
                >
                  <Octicon name="download" size={14} /> 下载
                </button>
              </div>
            ))}
          </div>
        )}
        <div className="release-source">
          <span className="release-source-label">源码</span>
          <button
            className="btn btn-sm btn-default"
            onClick={() => startDownload({ kind: 'repo-zip', repo: full, ref: r.tag_name, filename: `${repoName}-${r.tag_name}.zip` })}
          >
            <Octicon name="download" size={14} /> ZIP
          </button>
          <button
            className="btn btn-sm btn-default"
            onClick={() => startDownload({ kind: 'repo-tar', repo: full, ref: r.tag_name, filename: `${repoName}-${r.tag_name}.tar.gz` })}
          >
            <Octicon name="download" size={14} /> TAR.GZ
          </button>
        </div>
      </div>

      {r.name && <h3 className="release-name">{r.name}</h3>}
      {r.body && (
        <>
          <button className="release-notes-toggle" onClick={() => setExpanded((v) => !v)}>
            <Octicon name={expanded ? 'chevron-down' : 'chevron-right'} size={14} />
            {expanded ? '收起发行说明' : '展开发行说明'}
          </button>
          {expanded && (
            <div className="release-body">
              <Markdown text={r.body} owner={full.split('/')[0]} repo={full.split('/')[1]} branch={defaultBranch} />
            </div>
          )}
        </>
      )}
    </div>
  )
}

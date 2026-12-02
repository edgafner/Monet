// Pure edits of the four dorka files the release workflow touches. No I/O here: main.ts reads and writes.

export type MonetLine = { branch: string; version: string; sinceBuild: string; untilBuild: string; zipUrl: string }

const MAX_LINES = 3

export function lineFor(version: string, sinceBuild: string, untilBuild: string): MonetLine {
  return {
    branch: sinceBuild.split('.')[0],
    version,
    sinceBuild,
    untilBuild,
    zipUrl: `https://github.com/edgafner/Monet/releases/download/${version}/Monet-${version}.zip`,
  }
}

const sameLine = (a: MonetLine, b: MonetLine) =>
  a.branch === b.branch && a.version === b.version && a.sinceBuild === b.sinceBuild && a.untilBuild === b.untilBuild && a.zipUrl === b.zipUrl

// Sets this release's IDE line in monet.json: replaces the line of its branch or adds one, sorts by branch, keeps three.
export function upsertLine(monetJson: string, line: MonetLine): { text: string; changed: boolean; dropped: string | null } {
  const data = JSON.parse(monetJson) as { lines: MonetLine[] }
  const lines: MonetLine[] = Array.isArray(data.lines) ? data.lines : []
  const existing = lines.find((l) => l.branch === line.branch)
  if (existing && sameLine(existing, line)) return { text: monetJson, changed: false, dropped: null }
  const next = [...lines.filter((l) => l.branch !== line.branch), line].sort((a, b) => Number(a.branch) - Number(b.branch))
  let dropped: string | null = null
  if (next.length > MAX_LINES) dropped = next.shift()!.branch
  // The incoming line is itself the lowest of four: nothing to write, but the caller is told which branch was left out.
  if (dropped === line.branch) return { text: monetJson, changed: false, dropped }
  data.lines = next
  return { text: JSON.stringify(data, null, 2) + '\n', changed: true, dropped }
}

// The text of plugin.xml's <description>: the inside of its CDATA block, or the text with the five XML entities unescaped.
export function descriptionFromPluginXml(pluginXml: string): string {
  const m = /<description(?:\s[^>]*)?>([\s\S]*?)<\/description>/.exec(pluginXml)
  if (!m) throw new Error('plugin.xml has no <description>')
  const body = m[1].trim()
  const cdata = /^<!\[CDATA\[([\s\S]*)\]\]>$/.exec(body)
  if (cdata) return cdata[1].trim()
  const entities: Record<string, string> = { lt: '<', gt: '>', quot: '"', apos: "'", amp: '&' }
  return body.replace(/&(lt|gt|quot|apos|amp);/g, (_, name: string) => entities[name]).trim()
}

// Sets monet.json's description; the text is returned byte for byte when it already has this one.
export function setDescription(monetJson: string, description: string): { text: string; changed: boolean } {
  const data = JSON.parse(monetJson) as { description?: string }
  if (data.description === description) return { text: monetJson, changed: false }
  data.description = description
  return { text: JSON.stringify(data, null, 2) + '\n', changed: true }
}

const DATE = /^(\d{4})\.(\d{1,2})\.(\d{1,2})$/
const pad = (v: string): string => {
  const m = DATE.exec(v.trim())
  if (!m) throw new Error(`not a YYYY.MM.DD date: '${v}'`)
  return `${m[1]}.${m[2].padStart(2, '0')}.${m[3].padStart(2, '0')}`
}
const nextDay = (v: string): string => {
  const [y, m, d] = pad(v).split('.').map(Number)
  const t = new Date(Date.UTC(y, m - 1, d + 1))
  const p = (n: number) => String(n).padStart(2, '0')
  return `${t.getUTCFullYear()}.${p(t.getUTCMonth() + 1)}.${p(t.getUTCDate())}`
}

// The dorka version for this release: today, or the day after the newest published release when today is taken;
// an unreleased current version newer than every published release is kept.
export function nextDorkaVersion(current: string, today: string, released: string[]): string {
  const published = released.map((r) => r.trim()).filter((r) => DATE.test(r)).map(pad)
  const newest = published.reduce<string | null>((max, r) => (max === null || r > max ? r : max), null)
  const cur = pad(current)
  if (!published.includes(cur) && (newest === null || cur > newest)) return cur
  const t = pad(today)
  return newest !== null && t <= newest ? nextDay(newest) : t
}

function replaceOnce(text: string, re: RegExp, replacement: (m: RegExpMatchArray) => string, what: string): string {
  const global = new RegExp(re.source, re.flags.includes('g') ? re.flags : re.flags + 'g')
  const found = [...text.matchAll(global)]
  if (found.length !== 1) throw new Error(`expected exactly one ${what} line, found ${found.length}`)
  const m = found[0]
  return text.slice(0, m.index) + replacement(m) + text.slice(m.index! + m[0].length)
}

export function setGradleVersion(gradleProperties: string, version: string): string {
  return replaceOnce(gradleProperties, /^dorkaVersion=.*$/m, () => `dorkaVersion=${version}`, 'dorkaVersion=')
}

export function setConfVersion(applicationConf: string, version: string): string {
  return replaceOnce(applicationConf, /^(\s*)dorkaVersion = ".*"$/m, (m) => `${m[1]}dorkaVersion = "${version}"`, 'dorkaVersion = "…"')
}

// Adds `entry` (a full "- ..." line) to the Unreleased "### Changed" list, once.
export function addChangelogLine(changelog: string, entry: string): string {
  const unreleased = changelog.search(/^## \[\[Unreleased\]\][^\n]*$/m)
  if (unreleased < 0) throw new Error('CHANGELOG has no "## [[Unreleased]]" section')
  const rest = changelog.slice(unreleased)
  const nextRelease = rest.slice(2).search(/^## /m)
  const sectionEnd = unreleased + (nextRelease < 0 ? rest.length : nextRelease + 2)
  const section = changelog.slice(unreleased, sectionEnd)
  const heading = /^### Changed[ \t]*\n/m.exec(section)
  if (!heading) throw new Error('the Unreleased section has no "### Changed" heading')
  const bodyStart = heading.index + heading[0].length
  const after = section.slice(bodyStart)
  const nextHeading = after.search(/^###? /m)
  const bodyEnd = nextHeading < 0 ? after.length : nextHeading
  const body = after.slice(0, bodyEnd).trim()
  if (body.split('\n').some((l) => l === entry)) return changelog
  const newBody = (body === '' ? '' : body + '\n') + entry
  const rebuilt = section.slice(0, bodyStart) + '\n' + newBody + '\n\n' + after.slice(bodyEnd)
  return changelog.slice(0, unreleased) + rebuilt + changelog.slice(sectionEnd)
}

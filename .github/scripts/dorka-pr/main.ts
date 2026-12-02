// CLI of the release workflow: sets this release's IDE line in a checkout of edgafner/dorka and bumps dorka's version and
// changelog. Prints key=value lines for $GITHUB_OUTPUT. Computes every new text before it writes a file.
import { parseArgs } from 'node:util'
import { readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { addChangelogLine, descriptionFromPluginXml, lineFor, nextDorkaVersion, setConfVersion, setDescription, setGradleVersion, upsertLine } from './edit.ts'

const { values } = parseArgs({
  options: {
    dorka: { type: 'string' },
    version: { type: 'string' },
    since: { type: 'string' },
    until: { type: 'string' },
    today: { type: 'string' },
    released: { type: 'string' },
    'plugin-xml': { type: 'string' },
  },
  strict: true,
})
for (const key of ['dorka', 'version', 'since', 'until', 'today', 'released', 'plugin-xml'] as const) {
  if (!values[key]) throw new Error(`missing --${key}`)
}
const dorka = values.dorka!
const monetPath = join(dorka, 'src/main/resources/plugins/monet.json')
const gradlePath = join(dorka, 'gradle.properties')
const confPath = join(dorka, 'src/main/resources/application.conf')
const changelogPath = join(dorka, 'CHANGELOG.md')

const line = lineFor(values.version!, values.since!, values.until!)
const upserted = upsertLine(readFileSync(monetPath, 'utf8'), line)
// An incoming line that dorka does not serve is left out whole: the description changes nothing either.
if (upserted.dropped === line.branch) {
  console.log('changed=false')
  console.log(`dropped=${upserted.dropped}`)
  process.exit(0)
}
const described = setDescription(upserted.text, descriptionFromPluginXml(readFileSync(values['plugin-xml']!, 'utf8')))
const monet = { text: described.text, changed: upserted.changed || described.changed, dropped: upserted.dropped }
if (!monet.changed) {
  console.log('changed=false')
  process.exit(0)
}

const gradle = readFileSync(gradlePath, 'utf8')
const current = /^dorkaVersion=(.*)$/m.exec(gradle)?.[1]
if (!current) throw new Error('gradle.properties has no dorkaVersion= line')
const released = readFileSync(values.released!, 'utf8').split('\n')
const dorkaVersion = nextDorkaVersion(current.trim(), values.today!, released)

const newGradle = setGradleVersion(gradle, dorkaVersion)
const newConf = setConfVersion(readFileSync(confPath, 'utf8'), dorkaVersion)
const newChangelog = addChangelogLine(readFileSync(changelogPath, 'utf8'), `- Monet ${line.version} for IDE ${line.branch}`)

writeFileSync(monetPath, monet.text)
writeFileSync(gradlePath, newGradle)
writeFileSync(confPath, newConf)
writeFileSync(changelogPath, newChangelog)
console.log('changed=true')
console.log(`branch=${line.branch}`)
console.log(`dorka_version=${dorkaVersion}`)
console.log(`dropped=${monet.dropped ?? ''}`)

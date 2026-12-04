import { describe, test } from 'node:test'; import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

// The customization-icons skill holds the icon guidance (spec "Guidance"); tools.json only points at it, in one place.
const SKILL = new URL('../../claude-plugin/skills/customization-icons/SKILL.md', import.meta.url)
const TOOLS_JSON = new URL('../../claude-plugin/tools.json', import.meta.url)
const README = new URL('../../claude-plugin/README.md', import.meta.url)

type Tools = { tools: { name: string; description: string }[] }

describe('skills', () => {
  test('the icons skill is in the plugin', () => {
    const skill = readFileSync(SKILL, 'utf8').replace(/\r\n/g, '\n')
    assert.match(skill, /^---\nname: customization-icons\ndescription: [^\n]+\n(?:[^\n]*\n)*?---\n/)
    for (const s of [
      'https://intellij-icons.jetbrains.design/data.json',
      'AllIcons.Toolwindows.ToolWindowPalette',
      'AllIcons.Nodes.Plugin',
      '@20x20',
      'com.intellij.vcs.git.icons.GitIcons',
    ]) {
      assert.ok(skill.includes(s), s)
    }
    // About 350 expui entries and some suffixed values name no AllIcons field in 263: the search skips the first, the text explains the second.
    assert.ok(skill.includes('i["section"].startswith("expui")'), 'the search skips expui sections')
    assert.match(skill, /@\d+x\d+` is `AllIcons\.[A-Za-z.]+_\d+x\d+`/)
  })

  test('the README lists the skill', () => {
    assert.match(readFileSync(README, 'utf8'), /`customization-icons`/)
  })

  test('customization_create points at the skill, and only there', () => {
    const tools = (JSON.parse(readFileSync(TOOLS_JSON, 'utf8')) as Tools).tools
    const create = tools.find((t) => t.name === 'customization_create')
    assert.ok(create, 'customization_create is in tools.json')
    assert.match(create.description, /customization-icons/)
    assert.equal(tools.filter((t) => t.description.includes('customization-icons')).length, 1)
  })
})

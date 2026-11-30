import type { MarkdownOptions } from 'vitepress'

type ShikiTransformer = NonNullable<MarkdownOptions['codeTransformers']>[number]
type ThemedToken = Parameters<NonNullable<ShikiTransformer['tokens']>>[0][number][number]

// The code colors of the docs. Their values are the --uni-code-* variables in theme/custom.css, which
// the home page (theme/UniHome.vue) uses too.
const color = (name: string) => `var(--uni-code-${name})`

const rule = (name: string, ...scope: string[]) => ({
  scope,
  settings: { foreground: color(name) }
})

/** The Shiki theme of every code block. Later rules win over earlier ones of the same scope depth. */
export const uniCodeTheme: NonNullable<MarkdownOptions['theme']> = {
  name: 'uni',
  type: 'dark',
  fg: color('fg'),
  bg: color('bg'),
  settings: [
    { settings: { foreground: color('fg'), background: color('bg') } },
    rule('keyword', 'keyword', 'storage', 'constant.language', 'entity.name.tag', 'variable.language'),
    rule('type', 'entity.name.class', 'entity.name.type', 'entity.name.namespace', 'support.class', 'support.type',
      'entity.other.inherited-class', 'entity.other.attribute-name', 'support.type.property-name.json'),
    rule('function', 'entity.name.function', 'support.function', 'entity.name.command'),
    rule('number', 'constant.numeric', 'keyword.other.unit', 'constant.other.color'),
    rule('string', 'string', 'constant.character', 'keyword.interpolation', 'punctuation.definition.string',
      'punctuation.definition.character', 'meta.template.expression'),
    rule('fg', 'keyword.operator', 'punctuation.separator', 'punctuation.terminator'),
    rule('comment', 'comment', 'punctuation.definition.comment')
  ]
}

/** A definition, a call with arguments or a block, or a UniTest assertion written as an operator. */
export function isFunction(name: string, before: string, after: string): boolean {
  return /\bdef $/.test(before) || /^(\(|\[| \{)/.test(after) || /^should[A-Z]/.test(name)
}

/** Parts of a Scala line that TextMate grammars do not tell apart: annotations, calls, and `%%`. */
function scalaParts(line: string): { start: number; end: number; color: string }[] {
  const parts: { start: number; end: number; color: string }[] = []
  for (const m of line.matchAll(/(@\w+)|(%+)|\b([a-z_]\w*)\b/g)) {
    const end = m.index + m[0].length
    const name = m[1] ? 'annotation' : m[2] ? 'op' : isFunction(m[3], line.slice(0, m.index), line.slice(end)) ? 'function' : ''
    if (name) parts.push({ start: m.index, end, color: color(name) })
  }
  return parts
}

/** Colors the parts above, without touching strings, comments, and keywords. */
export const scalaTokens: ShikiTransformer = {
  name: 'uni:scala-tokens',
  tokens(lines) {
    if (this.options.lang !== 'scala') return
    return lines.map((line) => {
      const parts = scalaParts(line.map((t) => t.content).join(''))
      let offset = 0
      return line.flatMap((token) => {
        const start = offset
        const end = (offset += token.content.length)
        const annotation = parts.some((p) => p.color === color('annotation') && p.start < end && start < p.end)
        if (token.color !== color('fg') && !(annotation && token.color === color('type'))) return [token]
        const out: ThemedToken[] = []
        let at = start
        const push = (to: number, c?: string) => {
          if (to > at) out.push({ ...token, content: token.content.slice(at - start, to - start), offset: token.offset + at - start, color: c ?? token.color })
          at = Math.max(at, to)
        }
        for (const p of parts) {
          if (p.end <= start || p.start >= end) continue
          push(Math.max(p.start, start))
          push(Math.min(p.end, end), p.color)
        }
        push(end)
        return out
      })
    })
  }
}

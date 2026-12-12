function append(tokens, token) {
  if (token.type === 'text' && !token.text) return
  const last = tokens.at(-1)
  if (last?.type === 'text' && token.type === 'text') last.text += token.text
  else tokens.push({ ...token })
}

function text(tokens) {
  return tokens.map(token => token.type === 'text' ? token.text : `[${token.reference.number}]`).join('')
}

function trim(tokens) {
  if (tokens[0]?.type === 'text') tokens[0].text = tokens[0].text.trimStart()
  if (tokens.at(-1)?.type === 'text') tokens.at(-1).text = tokens.at(-1).text.trimEnd()
  return tokens.filter(token => token.type !== 'text' || token.text)
}

// 保留引用对象，不把已解析的数字编号重新当成Markdown链接解析。
function cells(tokens) {
  const result = [[]]
  let escaped = false, codeTicks = 0, separators = 0
  for (const token of tokens) {
    if (token.type !== 'text') { append(result.at(-1), token); continue }
    for (let i = 0; i < token.text.length; i++) {
      const char = token.text[i]
      if (escaped) {
        append(result.at(-1), { type: 'text', text: char === '|' ? '|' : `\\${char}` })
        escaped = false
      } else if (char === '\\') escaped = true
      else if (char === '`') {
        let end = i + 1
        while (token.text[end] === '`') end++
        const count = end - i
        codeTicks = codeTicks === count ? 0 : codeTicks || count
        append(result.at(-1), { type: 'text', text: token.text.slice(i, end) })
        i = end - 1
      } else if (char === '|' && !codeTicks) { result.push([]); separators++ }
      else append(result.at(-1), { type: 'text', text: char })
    }
  }
  if (escaped) append(result.at(-1), { type: 'text', text: '\\' })
  if (!separators) return null
  if (/^\s*\|/.test(text(tokens))) result.shift()
  // Only remove an empty boundary cell; an escaped trailing pipe is content.
  if (!text(result.at(-1)).trim()) result.pop()
  return result.map(trim)
}

/** 只识别表格块；其余正文继续按文本显示，模型HTML不会被执行。 */
export function createReportBlocks(tokens) {
  const lines = [[]]
  for (const token of tokens) {
    if (token.type !== 'text') { append(lines.at(-1), token); continue }
    const parts = token.text.split(/\r?\n/)
    parts.forEach((part, index) => {
      if (index) lines.push([])
      append(lines.at(-1), { type: 'text', text: part })
    })
  }
  const blocks = []
  let pending = [], pendingLines = 0, fence = null
  function flush() {
    if (pendingLines) blocks.push({ type: 'text', tokens: pending })
    pending = []; pendingLines = 0
  }
  for (let i = 0; i < lines.length; i++) {
    const marker = text(lines[i]).match(/^\s{0,3}(`{3,}|~{3,})(.*)$/)
    if (marker) {
      if (!fence) fence = marker[1]
      else if (marker[1][0] === fence[0] && marker[1].length >= fence.length && !marker[2].trim()) fence = null
    }
    const headers = !fence && !marker ? cells(lines[i]) : null
    const divider = headers && i + 1 < lines.length ? cells(lines[i + 1]) : null
    if (headers?.length >= 2 && divider?.length === headers.length
        && divider.every(cell => /^:?-{3,}:?$/.test(text(cell)))) {
      flush()
      const alignments = divider.map(cell => {
        const value = text(cell)
        return value.startsWith(':') && value.endsWith(':') ? 'center' : value.endsWith(':') ? 'right' : 'left'
      })
      const rows = []
      i += 2
      while (i < lines.length) {
        const row = cells(lines[i])
        if (!row || row.length !== headers.length) break
        rows.push(row); i++
      }
      i--
      blocks.push({ type: 'table', headers, rows, alignments })
    } else {
      if (pendingLines++) append(pending, { type: 'text', text: '\n' })
      lines[i].forEach(token => append(pending, token))
    }
  }
  flush()
  return blocks
}

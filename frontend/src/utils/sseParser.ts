import type { SSEMessage } from '../types/transport.ts'

export class SSEParser {
  private buffer = ''
  private started = false
  private dataLines: string[] = []
  private eventType = 'message'
  private lastId: string | null = null
  private retry: number | null = null

  push(chunk: string): SSEMessage[] {
    if (!this.started) {
      this.started = true
      if (chunk.startsWith('\uFEFF')) chunk = chunk.slice(1)
    }
    this.buffer += chunk
    const messages: SSEMessage[] = []
    while (true) {
      const boundary = this.nextBoundary()
      if (boundary === null) break
      const line = this.buffer.slice(0, boundary.index)
      this.buffer = this.buffer.slice(boundary.index + boundary.length)
      this.processLine(line, messages)
    }
    return messages
  }

  finish(): SSEMessage[] {
    const messages: SSEMessage[] = []
    if (this.buffer === '\r') {
      this.buffer = ''
      this.processLine('', messages)
    }
    this.buffer = ''
    this.dataLines = []
    this.eventType = 'message'
    this.retry = null
    return messages
  }

  private nextBoundary(): { index: number; length: number } | null {
    for (let index = 0; index < this.buffer.length; index += 1) {
      const character = this.buffer[index]
      if (character === '\n') return { index, length: 1 }
      if (character === '\r') {
        if (index === this.buffer.length - 1) return null
        return { index, length: this.buffer[index + 1] === '\n' ? 2 : 1 }
      }
    }
    return null
  }

  private processLine(line: string, messages: SSEMessage[]): void {
    if (line === '') {
      this.dispatch(messages)
      return
    }
    if (line.startsWith(':')) return
    const separator = line.indexOf(':')
    const field = separator < 0 ? line : line.slice(0, separator)
    let value = separator < 0 ? '' : line.slice(separator + 1)
    if (value.startsWith(' ')) value = value.slice(1)
    if (field === 'data') {
      this.dataLines.push(value)
    } else if (field === 'event') {
      this.eventType = value || 'message'
    } else if (field === 'id') {
      if (!value.includes('\u0000')) this.lastId = value
    } else if (field === 'retry') {
      if (/^\d+$/.test(value)) this.retry = Number(value)
    }
  }

  private dispatch(messages: SSEMessage[]): void {
    if (this.dataLines.length > 0) {
      messages.push({
        id: this.lastId,
        event: this.eventType || 'message',
        data: this.dataLines.join('\n'),
        retry: this.retry,
      })
    }
    this.dataLines = []
    this.eventType = 'message'
    this.retry = null
  }
}

export function createSSEParser(): SSEParser {
  return new SSEParser()
}

// Checks that the stylesheet and the app are both in Vite's build
import { readdirSync, readFileSync } from 'node:fs'

const dir = new URL('./dist/assets/', import.meta.url)
const read = (ext) =>
  readdirSync(dir)
    .filter((f) => f.endsWith(ext))
    .map((f) => readFileSync(new URL(f, dir), 'utf8'))
    .join('\n')

for (const [ext, text] of [
  ['.css', '.uni-button'],
  ['.js', 'Hello Vite']
]) {
  if (!read(ext).includes(text)) {
    throw new Error(`${text} is not in the ${ext} files of ${dir}`)
  }
}

// Checks that the stylesheet and the app are both in Vite's build
import { readdirSync, readFileSync } from 'node:fs'

const dir = 'dist/assets'
const read = (ext) =>
  readdirSync(dir)
    .filter((f) => f.endsWith(ext))
    .map((f) => readFileSync(`${dir}/${f}`, 'utf8'))
    .join('\n')

for (const [ext, text] of [
  ['.css', '.uni-button'],
  ['.js', 'Hello Vite']
]) {
  if (!read(ext).includes(text)) {
    throw new Error(`${text} is not in the ${ext} files of ${dir}`)
  }
}

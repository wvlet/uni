// Fails when a page in docs/public/slides/ was not built from the committed deck source.
// treasure-deck embeds the source in the page it builds: the text files as they are, and the
// SHA-256 of each image. This check needs only Node.js, so CI can run it without treasure-deck.
//
//   node slides/check.mjs
import { createHash } from 'node:crypto'
import { existsSync, readdirSync, readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const slides = dirname(fileURLToPath(import.meta.url))
const sha256 = (file) => createHash('sha256').update(readFileSync(file)).digest('hex')

function differences(folder, files, media) {
  const changed = (name, same) => {
    const file = join(folder, name)
    return existsSync(file) && same(file) ? [] : [file]
  }
  return [
    ...Object.entries(files).flatMap(([name, text]) => changed(name, (f) => readFileSync(f, 'utf8') === text)),
    ...Object.entries(media).flatMap(([name, { sha256: hash }]) => changed(name, (f) => sha256(f) === hash))
  ]
}

const decks = readdirSync(slides).filter((name) => existsSync(join(slides, name, `${name}.md`)))
if (decks.length === 0) throw new Error(`no deck found in ${slides}`)

let failed = false
for (const deck of decks) {
  const page = join(slides, '../docs/public/slides', `${deck}.html`)
  const source = readFileSync(page, 'utf8').match(/<script type="application\/json" id="deck-source">(.*?)<\/script>/s)
  if (!source) throw new Error(`${page}: the embedded deck source is missing`)
  const { files, media, theme, themeFolder } = JSON.parse(source[1])
  const localCss = join(slides, deck, 'theme.css')
  const stale = [
    ...differences(join(slides, deck), files, media),
    // Only a deck whose theme is a folder embeds it
    ...(themeFolder ? differences(join(slides, theme), themeFolder.files, themeFolder.media) : []),
    // treasure-deck picks this file up without a reference in the Markdown
    ...(existsSync(localCss) && !('theme.css' in files) ? [localCss] : [])
  ]
  if (stale.length > 0) {
    failed = true
    console.error(`${page} was not built from the current ${stale.join(', ')}. Run slides/build.sh ${deck} and commit the page.`)
  } else {
    console.log(`${deck}: the page matches its source`)
  }
}
process.exit(failed ? 1 : 0)

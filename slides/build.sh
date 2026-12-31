#!/usr/bin/env bash
# Builds a deck into docs/public/slides/ and adds the Open Graph and Twitter card tags that
# treasure-deck doesn't write, so a shared link shows the title, description, and card image.
#
#   slides/build.sh uni-for-engineers
#
# The card image is docs/public/slides/<deck>-card.png (1280x640, the title slide).
set -euo pipefail

deck_name="${1:?usage: slides/build.sh <deck>}"
cd "$(dirname "$0")"

deck_cmd=(deck)
command -v deck >/dev/null || deck_cmd=(npx @treasure-ai/treasure-deck)

out="../docs/public/slides/${deck_name}.html"
"${deck_cmd[@]}" check "${deck_name}"
"${deck_cmd[@]}" build "${deck_name}/${deck_name}.md" -o "${out}"

node - "${out}" "${deck_name}" <<'EOF'
const fs = require('fs');
const [file, name] = process.argv.slice(2);
const html = fs.readFileSync(file, 'utf8');
const head = html.slice(0, html.indexOf('</head>'));
const pick = (re) => (head.match(re) || [])[1];
const title = pick(/<title>([^<]*)<\/title>/);
const description = pick(/<meta name="description" content="([^"]*)"/);
if (!title || !description) throw new Error(`${file}: <title> or meta description is missing`);
const base = 'https://wvlet.org/uni/slides';
const tags = [
  ['property', 'og:type', 'website'],
  ['property', 'og:site_name', 'Uni'],
  ['property', 'og:title', title],
  ['property', 'og:description', description],
  ['property', 'og:url', `${base}/${name}.html`],
  ['property', 'og:image', `${base}/${name}-card.png`],
  ['property', 'og:image:width', '1280'],
  ['property', 'og:image:height', '640'],
  ['name', 'twitter:card', 'summary_large_image'],
  ['name', 'twitter:title', title],
  ['name', 'twitter:description', description],
  ['name', 'twitter:image', `${base}/${name}-card.png`],
].map(([attr, key, value]) => `<meta ${attr}="${key}" content="${value}">`).join('\n');
fs.writeFileSync(file, html.replace('</title>', `</title>\n${tags}`));
console.log(`${file}: added Open Graph and Twitter card tags`);
EOF

node check.mjs

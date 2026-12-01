# Scroll the code in stacked gallery cards

## Goals

- A reader can reach the last line of code in every docs embed, at any width.

## Background

- Below 760px a card stacks its views. Docs embeds are about 690px wide, so they always stack.
- In that column, the Code tab's box (`.story-code-full`) has no `min-height: 0`. It grows to the code's full height,
  and the card clips it. The wide layout is a row, so it scrolls already.
- Split is clipped too: the preview holds 200px and the side view 55%, which is more than a short card has.
- #1244 made three embeds in `docs/rx/operators.md` tall to work around it.

## Design

Lane: UI — a visual bug fix on an existing screen. The prototype card decides.

- User flow: open a docs page with an embed, pick Code or Split, and scroll the code to its last line.
- The Code tab stays inside the card, so its code block scrolls.
- Stacked Split: the side view may shrink, and the preview keeps 200px or half of a shorter card.
- The gallery's own cards share these rules, so they get the same fix.
- The three tall embeds shrink to the height their Preview needs. Other embeds keep theirs.
- Tests load the real `gallery.css` and scroll the code to its last line; they fail without the fix.

## Alternatives and Why Not?

- Taller embeds: some code is over 2000px tall, and each new story would need its own height.
- Scroll the whole card: the toolbar and view tabs would scroll away.

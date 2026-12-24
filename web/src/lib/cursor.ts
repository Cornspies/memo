/** How many lines above and below the cursor are compared. */
const CONTEXT = 20;

/**
 * Where a cursor at `offset` in `before` belongs in `after`, the same text with other lines changed: in the
 * same line, and if there are several, in the one with the most of the same lines around it.
 */
export function follow(before: string, after: string, offset: number): number {
  const old = before.split("\n");
  const now = after.split("\n");
  const above = before.slice(0, offset).split("\n");
  const row = above.length - 1;
  const column = above[row].length;
  const fit = (at: number) => {
    let same = now[at] === old[row] ? 2 * CONTEXT + 1 : 0;
    for (let n = 1; n <= Math.min(CONTEXT, row) && old[row - n] === now[at - n]; n++) same++;
    for (let n = 1; n <= Math.min(CONTEXT, old.length - 1 - row) && old[row + n] === now[at + n]; n++) same++;
    return same;
  };
  // Of equal places, the one as far as before from the end that did not change.
  const start = above.every((line, n) => n === row || line === now[n]) ? row : now.length - old.length + row;
  let best = Math.min(Math.max(start, 0), now.length - 1);
  let most = fit(best);
  for (let at = 0; at < now.length; at++) {
    const same = fit(at);
    if (same > most) [best, most] = [at, same];
  }
  const line = now[best];
  const inLine = line.startsWith(above[row]) ? column : Math.max(0, line.length - old[row].length + column);
  return now.slice(0, best).reduce((sum, l) => sum + l.length + 1, 0) + inLine;
}

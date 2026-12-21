/** Pure request-generation gate shared with the UI; no credential storage. */
export class AiRequestGate {
  private generation = 0
  invalidate() { return ++this.generation }
  begin() { return ++this.generation }
  current(token: number) { return token === this.generation }
}

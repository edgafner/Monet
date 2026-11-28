// The halves of Monet fit when their protocol numbers are equal. The IDE plugin and the connector each carry one (tools.json).
export function versionFits(a: { protocol: number }, b: { protocol: number }): boolean {
  return a.protocol === b.protocol
}

// What the connector says when it cannot use the link (spec §7.3, §8.3). `ide` is the IDE's shown name, for example
// "IntelliJ IDEA 2026.3.1".

export type LinkOffState = 'no-ide' | 'not-installed' | 'link-off' | 'waiting'

export function linkOffText(state: LinkOffState, ide?: string): string {
  const the = ide ?? 'the IDE'
  switch (state) {
    case 'no-ide':
      return 'Monet: no IntelliJ IDEA or RustRover 2026.3 with the Monet IDE plugin is running. Start the IDE, then try again; run /monet to see the link.'
    case 'not-installed':
      return `Monet: ${ide ?? 'the IDE'} is running without the IDE plugin. Run /monet and choose "Install and connect".`
    case 'link-off':
      return `Monet: the IDE plugin is installed; switch the link on in ${the}, or restart it to finish the install.`
    case 'waiting':
      return `Monet: Waiting for you to allow the link in ${the}.`
  }
}

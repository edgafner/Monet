// The path fields of Claude's file tools that the private-folder guard checks (spec §7.3, findings §18.12): Read, Write and
// Edit `file_path`, NotebookEdit `notebook_path`, Grep and Glob `path`.
export const GUARDED_FIELDS: readonly string[] = ['file_path', 'path', 'notebook_path']

/** Every string among the guarded fields of a tool's input; any other value is left out. */
export function guardedPaths(input: Record<string, unknown>): string[] {
  const out: string[] = []
  for (const field of GUARDED_FIELDS) {
    const v = input[field]
    if (typeof v === 'string') out.push(v)
  }
  return out
}

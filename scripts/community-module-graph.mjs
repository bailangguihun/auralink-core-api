// Read only the source entries supplied from the ZIP. Constructing a
// SourceTextModule parses static imports and re-exports without linking or
// evaluating the service. Runtime import() and file reads are outside this graph.
import { readFileSync } from 'node:fs';
import { posix } from 'node:path';
import { pathToFileURL } from 'node:url';
import { SourceTextModule } from 'node:vm';

function localTarget(parent, specifier) {
  if (specifier.startsWith('node:')) return null;
  const path = specifier.split(/[?#]/, 1)[0];
  if (/[\u0000-\u001f\u007f]/.test(path) || path.includes(':') || path.includes('\\') || path.startsWith('/')) {
    throw Error(`non-portable module path ${specifier}`);
  }
  if (!path.startsWith('.')) return null; // Bare package imports are outside this graph.
  if (/%2f|%5c/i.test(path)) throw Error(`encoded separator in ${specifier}`);
  // Reject escape *before* URL normalization clamps traversal at the filesystem root.
  const relative = posix.join(posix.dirname(parent), decodeURIComponent(path));
  if (!relative.startsWith('src/')) throw Error(`module escapes src/: ${specifier}`);
  // Match Node's URL resolution, including the trailing slash on directory imports.
  const url = new URL(specifier, pathToFileURL('/' + parent));
  return decodeURIComponent(url.pathname.slice(1));
}

const modules = new Map(Object.entries(JSON.parse(readFileSync(0, 'utf8'))));
const reachable = new Set(['src/main.mjs']);
// Set iteration visits newly discovered dependencies exactly once, including cycles.
for (const name of reachable) {
  try {
    if (!modules.has(name)) throw Error('missing entry point');
    const module = new SourceTextModule(modules.get(name), { identifier: name });
    for (const request of module.dependencySpecifiers) {
      const target = localTarget(name, request);
      if (target === null) continue;
      if (!modules.has(target)) throw Error(`module not in archive: ${target}`);
      reachable.add(target);
    }
  } catch (error) {
    console.error(`${name}: ${error.message}`);
    process.exit(1);
  }
}
console.log(JSON.stringify([...reachable].sort()));

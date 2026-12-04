// Base64 of a sample file, for "source.data".
// Developer mode: read from {{samplesDir}} on disk (any file works).
// Safe mode (default): no filesystem access, so use the pre-encoded samples/b64/<name>.js (./encode-samples.sh).
function base64(name) {
  let fs;
  try {
    fs = require('fs');
  } catch (e) {
    return require('../samples/b64/' + name + '.js');
  }
  const path = require('path');
  const dir = bru.getEnvVar('samplesDir') || 'samples';
  return fs.readFileSync(path.resolve(bru.cwd(), dir, name)).toString('base64');
}

// Sets {{<prefix>Data}} and {{<prefix>Name}} for a request body.
function useFile(name, prefix) {
  prefix = prefix || 'file';
  bru.setVar(prefix + 'Data', base64(name));
  bru.setVar(prefix + 'Name', name);
}

module.exports = { base64, useFile };

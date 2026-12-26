// The browser injects its assets through InjectedScript.prepare: tests run exactly that text.
const fs = require('node:fs');
const vm = require('node:vm');
const kotlin = fs.readFileSync('app/src/main/java/com/reiniertutoriales/vireobrowsertv/adblock/InjectedScript.kt', 'utf8');
const SHARED = kotlin.split('SHARED = """')[1].split('"""')[0];
const prepare = (text) => text.split(/\r?\n/).map((l) => l.trim()).filter((l) => l && !l.startsWith('//')).join('\n')
    .replaceAll('__VIREO_SHARED__', () => SHARED);
module.exports = {
    prepare,
    asset: (path) => prepare(fs.readFileSync('app/src/main/assets/' + path, 'utf8')),
    /** The state that the scripts of one document share, as the browser reads it. */
    shared: (context) => vm.runInContext(SHARED, context)
};

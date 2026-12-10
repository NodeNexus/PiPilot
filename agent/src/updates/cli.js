#!/usr/bin/env node
// Publish an Android APK to the in-app update channel, on the Pi itself:
//   sudo -u pipilot PIPILOT_CONFIG=/etc/pipilot/config.json node /opt/pipilot/agent/src/updates/cli.js \
//        publish <file.apk> --version-code 2 --version-name 1.0.1 [--notes "…"]
//   … cli.js status
// The APK file must be readable by the pipilot user (e.g. copy it to /tmp first).
import fs from 'node:fs';
import { loadConfig } from '../config.js';
import { createUpdateService } from './updateService.js';

const [, , cmd, ...rest] = process.argv;
const opt = (name) => { const i = rest.indexOf(name); return i >= 0 ? rest[i + 1] : undefined; };
const updates = createUpdateService({ config: loadConfig() });

if (cmd === 'status') {
  console.log(JSON.stringify(updates.latest(), null, 2));
} else if (cmd === 'publish' && rest[0] && !rest[0].startsWith('--')) {
  const meta = await updates.publish(fs.createReadStream(rest[0]), {
    versionCode: Number(opt('--version-code')),
    versionName: opt('--version-name'),
    notes: opt('--notes') ?? '',
  });
  console.log(`Published ${meta.versionName} (${meta.versionCode}), ${meta.size} bytes, sha256 ${meta.sha256}`);
} else {
  console.error('Usage: cli.js publish <file.apk> --version-code N --version-name X [--notes "…"] | cli.js status');
  process.exit(2);
}

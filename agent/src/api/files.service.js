import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { pipeline } from 'node:stream/promises';
import { badRequest, conflict, tooLarge } from '../utils/errors.js';

const O_NOFOLLOW = fs.constants.O_NOFOLLOW ?? 0;

function meta(abs, rel, name) {
  const st = fs.lstatSync(abs);
  return {
    name: name ?? path.basename(abs), path: rel,
    type: st.isDirectory() ? 'dir' : st.isSymbolicLink() ? 'symlink' : st.isFile() ? 'file' : 'other',
    size: st.size, mode: (st.mode & 0o7777).toString(8), mtime: st.mtimeMs, uid: st.uid, gid: st.gid,
  };
}

/** Sniff whether a buffer looks like text (no NULs, valid-ish UTF-8). */
function isText(buf) {
  if (buf.includes(0)) return false;
  return !buf.toString('utf8').includes('�');
}

export function createFileService({ guard, maxReadBytes, maxUploadBytes }) {
  const join = (dir, name) => (dir ? `${dir}/${name}` : name);

  return {
    roots: () => guard.list(),

    list(rootName, rel) {
      const { abs, rel: r } = guard.resolve(rootName, rel);
      if (!fs.statSync(abs).isDirectory()) throw badRequest('Not a directory');
      const entries = fs.readdirSync(abs).slice(0, 5000).map((name) => {
        try { return meta(path.join(abs, name), join(r, name), name); } catch { return null; }
      }).filter(Boolean);
      entries.sort((a, b) => (a.type === 'dir') === (b.type === 'dir') ? a.name.localeCompare(b.name) : a.type === 'dir' ? -1 : 1);
      return { root: rootName, path: r, entries };
    },

    stat(rootName, rel) {
      const { abs, rel: r } = guard.resolve(rootName, rel);
      return meta(abs, r);
    },

    read(rootName, rel) {
      const { abs, rel: r } = guard.resolve(rootName, rel);
      const fd = fs.openSync(abs, fs.constants.O_RDONLY | O_NOFOLLOW);
      try {
        const st = fs.fstatSync(fd);
        if (!st.isFile()) throw badRequest('Not a regular file');
        if (st.size > maxReadBytes) throw tooLarge(`File exceeds ${maxReadBytes} bytes; use download`);
        const buf = Buffer.alloc(st.size);
        fs.readSync(fd, buf, 0, st.size, 0);
        const text = isText(buf);
        return {
          path: r, size: st.size, mtime: st.mtimeMs,
          sha256: crypto.createHash('sha256').update(buf).digest('hex'),
          encoding: text ? 'utf8' : 'base64', content: text ? buf.toString('utf8') : buf.toString('base64'),
        };
      } finally { fs.closeSync(fd); }
    },

    /** Atomic write. If expectedSha256 is given, refuses when the file changed since it was read. */
    write(rootName, rel, { content, encoding = 'utf8', expectedSha256 = null, createOnly = false }) {
      const { abs, rel: r } = guard.resolve(rootName, rel, { mustExist: false, write: true });
      const data = Buffer.from(content, encoding);
      if (data.length > maxReadBytes) throw tooLarge('Content too large for the editor; use upload');
      const exists = fs.existsSync(abs);
      if (createOnly && exists) throw conflict('File already exists');
      if (exists) {
        const st = fs.lstatSync(abs);
        if (!st.isFile()) throw badRequest('Not a regular file');
        if (expectedSha256) {
          const cur = crypto.createHash('sha256').update(fs.readFileSync(abs)).digest('hex');
          if (cur !== expectedSha256) throw conflict('File was modified since it was read', { currentSha256: cur });
        }
      }
      const tmp = path.join(path.dirname(abs), `.${path.basename(abs)}.pipilot-${crypto.randomBytes(4).toString('hex')}.tmp`);
      const mode = exists ? fs.statSync(abs).mode & 0o777 : 0o640;
      fs.writeFileSync(tmp, data, { mode, flag: 'wx' });
      fs.renameSync(tmp, abs);
      return meta(abs, r);
    },

    mkdir(rootName, rel) {
      const { abs, rel: r } = guard.resolve(rootName, rel, { mustExist: false, write: true });
      if (fs.existsSync(abs)) throw conflict('Already exists');
      fs.mkdirSync(abs, { mode: 0o750 });
      return meta(abs, r);
    },

    rename(rootName, from, to) {
      const src = guard.resolve(rootName, from, { write: true });
      const dst = guard.resolve(rootName, to, { mustExist: false, write: true });
      if (src.rel === '') throw badRequest('Cannot rename the root');
      if (fs.existsSync(dst.abs)) throw conflict('Destination already exists');
      fs.renameSync(src.abs, dst.abs);
      return meta(dst.abs, dst.rel);
    },

    /** Delete a regular file or an EMPTY directory (never recursive, never follows links). */
    remove(rootName, rel, confirmName) {
      const { abs, rel: r } = guard.resolve(rootName, rel, { write: true });
      if (r === '') throw badRequest('Cannot delete the root');
      if (confirmName !== path.basename(abs)) throw badRequest('Confirmation does not match the file name');
      const st = fs.lstatSync(abs);
      if (st.isDirectory()) {
        if (fs.readdirSync(abs).length) throw conflict('Directory is not empty; delete its contents first');
        fs.rmdirSync(abs);
      } else if (st.isFile() || st.isSymbolicLink()) fs.unlinkSync(abs);
      else throw badRequest('Not a regular file or directory');
      return { path: r, deleted: true };
    },

    /** Stream an upload to a temp file, then atomically move it into place. */
    async upload(rootName, rel, stream, { overwrite = false } = {}) {
      const { abs, rel: r } = guard.resolve(rootName, rel, { mustExist: false, write: true });
      if (fs.existsSync(abs) && !overwrite) throw conflict('File already exists');
      const tmp = `${abs}.pipilot-upload-${crypto.randomBytes(4).toString('hex')}`;
      let size = 0;
      const hash = crypto.createHash('sha256');
      try {
        await pipeline(stream, async function* limit(src) {
          for await (const chunk of src) {
            size += chunk.length;
            if (size > maxUploadBytes) throw tooLarge(`Upload exceeds ${maxUploadBytes} bytes`);
            hash.update(chunk);
            yield chunk;
          }
        }, fs.createWriteStream(tmp, { flags: 'wx', mode: 0o640 }));
        fs.renameSync(tmp, abs);
      } catch (err) {
        fs.rmSync(tmp, { force: true });
        throw err;
      }
      return { ...meta(abs, r), sha256: hash.digest('hex') };
    },

    openDownload(rootName, rel) {
      const { abs } = guard.resolve(rootName, rel);
      const fd = fs.openSync(abs, fs.constants.O_RDONLY | O_NOFOLLOW);
      const st = fs.fstatSync(fd);
      if (!st.isFile()) { fs.closeSync(fd); throw badRequest('Not a regular file'); }
      return { stream: fs.createReadStream(null, { fd }), size: st.size, name: path.basename(abs) };
    },
  };
}

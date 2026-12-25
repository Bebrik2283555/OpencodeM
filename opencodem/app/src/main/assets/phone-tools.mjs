import { spawn } from 'node:child_process';
import { appendFileSync, existsSync } from 'node:fs';
import { mkdir, readFile, unlink } from 'node:fs/promises';
import path from 'node:path';
import { deflateSync } from 'node:zlib';

function phoneLog(level, msg) {
  const line = `${new Date().toISOString()} ${level}/PHONE-JS ${msg}\n`;
  console.error(line.trimEnd());
  const logPath = process.env.MARGY_APP_LOG;
  if (logPath) {
    try { appendFileSync(logPath, line); } catch {}
  }
}

const crcTable = new Uint32Array(256);
for (let n = 0; n < 256; n++) {
  let c = n;
  for (let k = 0; k < 8; k++) c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
  crcTable[n] = c;
}

function crc32(b) {
  let c = -1;
  for (let i = 0; i < b.length; i++) c = (c >>> 8) ^ crcTable[(c ^ b[i]) & 0xff];
  return (c ^ -1) >>> 0;
}

function pngChunk(type, data) {
  const typeBuf = Buffer.from(type);
  const len = Buffer.alloc(4);
  len.writeUInt32BE(data.length, 0);
  const toCrc = Buffer.concat([typeBuf, data]);
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(crc32(toCrc), 0);
  return Buffer.concat([len, toCrc, crc]);
}

export function compressRawScreenshot(buf, options = {}) {
  // If already PNG format:
  if (buf.length >= 8 && buf[0] === 0x89 && buf[1] === 0x50 && buf[2] === 0x4E && buf[3] === 0x47) {
    return { bytes: buf, width: 0, height: 0, origW: 0, origH: 0, scale: 1 };
  }
  if (buf.length < 16) throw new Error('Invalid screenshot buffer: too short');
  const origW = buf.readUInt32LE(0);
  const origH = buf.readUInt32LE(4);
  if (origW === 0 || origH === 0 || buf.length < 16 + origW * origH * 4) {
    throw new Error(`Corrupted screenshot buffer: ${origW}x${origH}, size ${buf.length}`);
  }
  const raw = buf.subarray(16);

  const scale = Math.max(1, Math.min(options.scale ?? 2, 8));
  let cropX = 0, cropY = 0, cropW = origW, cropH = origH;
  if (options.crop) {
    cropX = Math.max(0, Math.min(options.crop.x ?? 0, origW - 1));
    cropY = Math.max(0, Math.min(options.crop.y ?? 0, origH - 1));
    cropW = Math.max(1, Math.min(options.crop.width ?? (origW - cropX), origW - cropX));
    cropH = Math.max(1, Math.min(options.crop.height ?? (origH - cropY), origH - cropY));
  }

  const dw = Math.max(1, Math.floor(cropW / scale));
  const dh = Math.max(1, Math.floor(cropH / scale));
  const stride = dw * 4;
  const pixels = Buffer.alloc(dh * (stride + 1));

  for (let y = 0; y < dh; y++) {
    const rowOffset = y * (stride + 1);
    pixels[rowOffset] = 0; // Filter type: None
    const srcY = cropY + y * scale;
    for (let x = 0; x < dw; x++) {
      const srcX = cropX + x * scale;
      const srcIdx = (srcY * origW + srcX) * 4;
      const dstIdx = rowOffset + 1 + x * 4;
      pixels[dstIdx] = raw[srcIdx];
      pixels[dstIdx + 1] = raw[srcIdx + 1];
      pixels[dstIdx + 2] = raw[srcIdx + 2];
      pixels[dstIdx + 3] = raw[srcIdx + 3];
    }
  }

  const idat = deflateSync(pixels, { level: 6 });
  const sig = Buffer.from([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]);
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(dw, 0);
  ihdr.writeUInt32BE(dh, 4);
  ihdr[8] = 8;
  ihdr[9] = 6;
  ihdr[10] = 0;
  ihdr[11] = 0;
  ihdr[12] = 0;

  const png = Buffer.concat([
    sig,
    pngChunk('IHDR', ihdr),
    pngChunk('IDAT', idat),
    pngChunk('IEND', Buffer.alloc(0)),
  ]);

  return {
    bytes: png,
    width: dw,
    height: dh,
    origW,
    origH,
    scale,
    crop: options.crop ? { x: cropX, y: cropY, width: cropW, height: cropH } : null,
  };
}

export function phoneCommand(input, screenshot) {
  const number = key => {
    const n = input[key];
    if (!Number.isInteger(n) || n < 0 || n > 20000) throw new Error(`Invalid ${key}`);
    return String(n);
  };
  switch (input.action) {
    case 'screenshot': return ['/system/bin/screencap', screenshot];
    case 'tap': return ['/system/bin/input', 'tap', number('x'), number('y')];
    case 'swipe': return ['/system/bin/input', 'swipe', number('x'), number('y'), number('x2'), number('y2'), String(Math.min(input.duration ?? 300, 3000))];
    case 'text': {
      if (typeof input.text !== 'string' || input.text.length === 0) throw new Error('Specify text to type');
      return ['/system/bin/input', 'text', input.text.replaceAll(' ', '%s')];
    }
    case 'key': {
      const allowed = [
        'BACK', 'HOME', 'ENTER', 'APP_SWITCH', 'VOLUME_UP', 'VOLUME_DOWN',
        'TAB', 'DEL', 'FORWARD_DEL', 'ESCAPE', 'DPAD_UP', 'DPAD_DOWN', 'DPAD_LEFT', 'DPAD_RIGHT', 'SPACE',
        'POWER', 'SLEEP', 'WAKEUP', 'NOTIFICATIONS', 'QUICK_SETTINGS'
      ];
      if (!allowed.includes(input.key)) throw new Error('Unsupported key: ' + input.key);
      return ['/system/bin/input', 'keyevent', 'KEYCODE_' + input.key];
    }
    case 'screen_off': return ['/system/bin/input', 'keyevent', 'KEYCODE_SLEEP'];
    case 'open': {
      if (!input.url || !/^(https?|file|content):\/\/.+/i.test(input.url)) throw new Error('Invalid URL or URI for open action');
      return ['/system/bin/am', 'start', '-a', 'android.intent.action.VIEW', '-d', input.url];
    }
    case 'launch': {
      if (!/^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$/.test(input.package ?? '')) throw new Error('Invalid package name');
      return ['/system/bin/monkey', '-p', input.package, '-c', 'android.intent.category.LAUNCHER', '1'];
    }
    case 'dumpsys': {
      if (!/^[a-zA-Z0-9._-]+$/.test(input.service ?? '')) throw new Error('Specify one dumpsys service');
      return ['/system/bin/dumpsys', input.service];
    }
    case 'apps': return ['/system/bin/pm', 'list', 'packages', '-3'];
    default: throw new Error('Unsupported phone action');
  }
}

export async function registerPhone(ctx, turbo = false) {
  if (process.env.MARGY_PHONE_CONTROL !== 'true') {
    phoneLog('D', `registerPhone skipped: MARGY_PHONE_CONTROL=${process.env.MARGY_PHONE_CONTROL}`);
    return;
  }
  phoneLog('I', `registerPhone active turbo=${turbo} overlayPort=${process.env.MARGY_PHONE_OVERLAY_PORT ?? 'unset'}`);
  const headers = session => ({
    'Content-Type': 'application/json',
    'Authorization': 'Bearer ' + (process.env.MARGY_PHONE_TOKEN ?? ''),
    'X-Phone-Session': session,
  });
  const notifyOverlay = async (session, endpoint, body) => {
    const port = process.env.MARGY_PHONE_OVERLAY_PORT;
    if (!port) {
      phoneLog('W', `notifyOverlay(${endpoint}) skipped: no MARGY_PHONE_OVERLAY_PORT`);
      return false;
    }
    const t0 = Date.now();
    const payloadStr = body ? JSON.stringify(body) : undefined;
    const byteLen = payloadStr ? Buffer.byteLength(payloadStr, 'utf8') : 0;
    try {
      const res = await fetch(`http://127.0.0.1:${port}/${endpoint}`, {
        method: 'POST',
        headers: headers(session),
        body: payloadStr,
        signal: AbortSignal.timeout(3000),
      });
      const respText = await res.text();
      if (!res.ok) {
        phoneLog('W', `notifyOverlay(${endpoint}) bytes=${byteLen} -> HTTP ${res.status} (${Date.now() - t0}ms): ${respText}`);
      } else if (endpoint === 'clipboard/set') {
        phoneLog('D', `notifyOverlay(${endpoint}) bytes=${byteLen} -> ${res.status} (${Date.now() - t0}ms): ${respText}`);
      }
      return res.ok;
    } catch (err) {
      phoneLog('W', `notifyOverlay(${endpoint}) bytes=${byteLen} failed after ${Date.now() - t0}ms: ${err?.name ?? 'Error'}: ${err?.message ?? err}`);
      return false;
    }
  };

  const su = ['/system/bin/su', '/system/xbin/su'].find(file => existsSync(file));
  const runSu = (suArgs, signal) => {
    const t0 = Date.now();
    const command = suArgs.map(arg => "'" + arg.replaceAll("'", "'\\''") + "'").join(' ');
    return new Promise((resolve, reject) => {
      const child = spawn(su, ['-c', command], { signal, timeout: 25000, killSignal: 'SIGKILL' });
      let text = '';
      child.stdout.on('data', data => { text = (text + data).slice(-32000); });
      child.stderr.on('data', data => { text = (text + data).slice(-32000); });
      child.once('error', err => {
        phoneLog('E', `runSu(${suArgs[0]}) spawn error (${Date.now() - t0}ms): ${err.message}`);
        reject(err);
      });
      child.once('close', code => {
        const ms = Date.now() - t0;
        if (code === 0) {
          phoneLog('D', `runSu(${suArgs.slice(0, 2).join(' ')}) exit=0 (${ms}ms, outLen=${text.length})`);
          return resolve(text);
        }
        phoneLog('W', `runSu(${suArgs.slice(0, 2).join(' ')}) exit=${code} (${ms}ms): ${text.slice(0, 200)}`);
        reject(new Error(text || `Phone command exited: ${code}`));
      });
    });
  };

  const isAccessibilityAvailable = async session => {
    const port = process.env.MARGY_PHONE_OVERLAY_PORT;
    if (!port) {
      phoneLog('W', 'isAccessibilityAvailable: MARGY_PHONE_OVERLAY_PORT unset');
      return false;
    }
    try {
      const res = await fetch(`http://127.0.0.1:${port}/accessibility/status`, {
        headers: headers(session),
        signal: AbortSignal.timeout(3000),
      });
      if (!res.ok) {
        phoneLog('W', `isAccessibilityAvailable HTTP ${res.status}`);
        return false;
      }
      const data = await res.json();
      phoneLog('D', `isAccessibilityAvailable -> ${Boolean(data.available)}`);
      return Boolean(data.available);
    } catch (err) {
      phoneLog('W', `isAccessibilityAvailable failed: ${err?.name}: ${err?.message ?? err}`);
      return false;
    }
  };

  const executeAccessibilityAction = async (session, input, screenshotFile) => {
    const port = process.env.MARGY_PHONE_OVERLAY_PORT;
    if (!port) throw new Error('Phone overlay service port is not configured');
    const payload = { ...input };
    if (input.action === 'screenshot') {
      payload.file = screenshotFile;
    }
    const bodyStr = JSON.stringify(payload);
    const charLen = bodyStr.length;
    const byteLen = Buffer.byteLength(bodyStr, 'utf8');
    const t0 = Date.now();
    phoneLog('I', `executeAccessibilityAction(${input.action}) bodyChars=${charLen} bodyUtf8Bytes=${byteLen}`);
    let res;
    try {
      res = await fetch(`http://127.0.0.1:${port}/accessibility/action`, {
        method: 'POST',
        headers: headers(session),
        body: bodyStr,
        signal: AbortSignal.timeout(25000),
      });
    } catch (err) {
      phoneLog('E', `executeAccessibilityAction(${input.action}) fetch failed after ${Date.now() - t0}ms (bodyChars=${charLen}, bodyUtf8Bytes=${byteLen}): ${err?.name}: ${err?.message ?? err}`);
      throw err;
    }
    const rawResp = await res.text();
    const data = (() => { try { return JSON.parse(rawResp); } catch { return {}; } })();
    if (!res.ok) {
      phoneLog('W', `executeAccessibilityAction(${input.action}) HTTP ${res.status} (${Date.now() - t0}ms): ${rawResp.slice(0, 300)}`);
      throw new Error(data.error || `Accessibility action failed with HTTP ${res.status}`);
    }
    return data.output || 'Done';
  };

  await ctx.tool.transform(editor => editor.add({
    name: 'phone', options: { codemode: false, permission: 'phone' },
    description: 'Control this Android phone via root or Accessibility. For a sequence, call begin first and finish immediately when done or on error. Call one action at a time. Each action still requires its usual permission. Screenshots return an image (default 2x downscaled, optional scale and crop). Ask before actions affecting apps. Use normal read/write tools for files.',
    input: { type: 'object', properties: {
      action: { type: 'string', enum: ['begin','finish','screenshot','tap','swipe','key','text','open','launch','dumpsys','apps','screen_off'] },
      x: { type: 'integer', minimum: 0, maximum: 20000 }, y: { type: 'integer', minimum: 0, maximum: 20000 },
      x2: { type: 'integer', minimum: 0, maximum: 20000 }, y2: { type: 'integer', minimum: 0, maximum: 20000 },
      duration: { type: 'integer', minimum: 1, maximum: 3000 }, key: { type: 'string' }, text: { type: 'string' }, url: { type: 'string' }, package: { type: 'string' }, service: { type: 'string' },
      scale: { type: 'integer', minimum: 1, maximum: 8 },
      crop: {
        type: 'object',
        properties: {
          x: { type: 'integer', minimum: 0 },
          y: { type: 'integer', minimum: 0 },
          width: { type: 'integer', minimum: 1 },
          height: { type: 'integer', minimum: 1 },
        },
        required: ['x', 'y', 'width', 'height'],
        additionalProperties: false,
      },
    }, required: ['action'], additionalProperties: false },
    execute: async (input, context) => {
      const session = context.sessionID;
      if (input.action === 'finish') {
        if (!await notifyOverlay(session, 'overlay/finish')) throw new Error('Cannot end phone control for this chat');
        return { content: 'Phone control ended' };
      }
      const folder = path.join(process.env.XDG_CACHE_HOME, 'phone-screens');
      const image = path.join(folder, `screen-${Date.now()}.raw`);
      const args = input.action === 'begin' ? null : phoneCommand(input, image);
      const isScreenOff = input.action === 'screen_off' || (input.action === 'key' && (input.key === 'POWER' || input.key === 'SLEEP'));
      if (!turbo || isScreenOff) {
        await ctx.permission.assert({
          sessionID: context.sessionID,
          agent: context.agent,
          source: { type: 'tool', messageID: context.messageID, id: context.id },
          action: 'phone',
          resources: [isScreenOff ? 'screen_off:turn_off_screen' : (input.action + (input.package ? ':' + input.package : input.service ? ':' + input.service : ''))],
          save: isScreenOff ? [] : [input.action]
        });
      }
      context.signal?.throwIfAborted();
      if (input.action === 'begin') {
        if (!await notifyOverlay(session, 'overlay/begin')) throw new Error('Phone control is unavailable or busy');
        return { content: 'Phone control started. Call finish when done. Idle timeout 60 seconds.' };
      }
      const gesture = input.action === 'tap' || input.action === 'swipe';
      const capture = input.action === 'screenshot';
      const endpoint = gesture ? 'overlay/gesture' : capture ? 'overlay/start?hidden=1' : 'overlay/start';
      if (!await notifyOverlay(session, endpoint))
        throw new Error('Phone control is unavailable, busy or awaiting cancellation');
      try {
        if (capture || gesture) {
          await new Promise(r => setTimeout(r, 100));
          if (input.action === 'screenshot') {
            await mkdir(folder, { recursive: true });
          }
        }

        let output = '';
        context.signal?.throwIfAborted();
        const hasSuBinary = Boolean(su);
        const preferA11yKey = input.action === 'key' && ['APP_SWITCH', 'NOTIFICATIONS', 'QUICK_SETTINGS'].includes(input.key);
        if (input.action === 'text' && (/[^\x20-\x7E]/.test(input.text) || input.text.includes('%s'))) {
          if (await isAccessibilityAvailable(session)) {
            output = await executeAccessibilityAction(session, input, image);
          } else if (hasSuBinary && await notifyOverlay(session, 'clipboard/set', { text: input.text })) {
            output = await runSu(['/system/bin/input', 'keyevent', '279'], context.signal);
          } else {
            throw new Error('Enable OpencodeM Phone Control in Android Settings > Accessibility for Unicode text input.');
          }
        } else if (preferA11yKey && await isAccessibilityAvailable(session)) {
          output = await executeAccessibilityAction(session, input, image);
        } else if (hasSuBinary) {
          try {
            output = await runSu(args, context.signal);
          } catch (rootErr) {
            context.signal?.throwIfAborted();
            phoneLog('W', `su action=${input.action} failed: ${rootErr.message}; checking Accessibility fallback`);
            const hasA11y = await isAccessibilityAvailable(session);
            if (hasA11y) {
              output = await executeAccessibilityAction(session, input, image);
            } else if (input.action === 'launch') {
              try {
                const resolved = await runSu(['/system/bin/cmd', 'package', 'resolve-activity', '--brief', input.package], context.signal);
                const component = resolved.trim().split(/\r?\n/).pop()?.trim();
                if (!component || !component.includes('/')) throw rootErr;
                output = await runSu(['/system/bin/am', 'start', '-n', component], context.signal);
              } catch {
                throw rootErr;
              }
            } else {
              if (rootErr.message.includes('Permission denied') || rootErr.message.includes('rejected')) {
                throw new Error('Root access denied by Superuser manager (Magisk/KernelSU). Grant root to OpencodeM, or enable OpencodeM in Android Settings -> Accessibility.');
              }
              throw rootErr;
            }
          }
        } else {
          const hasA11y = await isAccessibilityAvailable(session);
          if (hasA11y) {
            output = await executeAccessibilityAction(session, input, image);
          } else {
            throw new Error('Neither root (/system/bin/su) nor OpencodeM Accessibility service is available. Enable «OpencodeM Phone Control» in Android Settings -> Accessibility.');
          }
        }

        if (input.action !== 'screenshot') return { content: output || 'Done' };
      } finally {
        // Restore the controls as soon as the input/capture completes, before PNG encoding.
        await notifyOverlay(session, 'overlay/end');
      }
      const rawBytes = await readFile(image).finally(() => unlink(image).catch(() => {}));
      const { bytes, width, height, origW, origH, scale, crop } = compressRawScreenshot(rawBytes, {
        scale: input.scale,
        crop: input.crop,
      });
      if (bytes.length > 2_500_000) {
        return { content: `Screenshot (${width}x${height}, ${bytes.length} bytes) is too large to attach inline.` };
      }
      const desc = origW > 0
        ? `Screen: ${origW}x${origH}. Screenshot: ${width}x${height} (scale 1/${scale}${crop ? `, crop ${crop.width}x${crop.height} at ${crop.x},${crop.y}` : ''}). Coordinates for tap/swipe are in screen pixels (0..${origW}, 0..${origH}).`
        : 'Screenshot captured.';
      return {
        content: [
          { type: 'text', text: desc },
          { type: 'file', uri: 'data:image/png;base64,' + bytes.toString('base64'), mime: 'image/png', name: 'screen.png' },
        ],
      };
    },
  }));
}

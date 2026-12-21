/* 把 qrcode-generator 与 protocol.js 内联进模板，生成单文件发送端 HTML
 * 用法：cd sender && npm install && node build-html.js
 */
const fs = require('fs');
const path = require('path');

const protoPath = path.join(__dirname, 'protocol.js');
const tplPath = path.join(__dirname, 'sender.template.html');
const qrPath = process.env.QRCODE_JS || require.resolve('qrcode-generator/qrcode.js');

const tpl = fs.readFileSync(tplPath, 'utf8');
const lib = fs.readFileSync(qrPath, 'utf8');
const proto = fs.readFileSync(protoPath, 'utf8');

const banner = '/*! qrcode-generator v1.4.4 · (c) Kazuhiko Arase · MIT License */\n';
const html = tpl.replace('/*__QRCODE_LIB__*/', () => banner + lib)
                .replace('/*__PROTOCOL__*/', () => '/*! LightCable protocol v2 */\n' + proto);

const outDir = path.join(__dirname, '..', 'release');
fs.mkdirSync(outDir, { recursive: true });
const out = path.join(outDir, 'LightCable-发送端.html');
fs.writeFileSync(out, html, 'utf8');
console.log('写出 ' + out + ' · ' + (Buffer.byteLength(html) / 1024).toFixed(1) + ' KB');

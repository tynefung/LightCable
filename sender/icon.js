/* 用 Chrome 渲染与 HTML 页头一致的 LC 图标，输出传统图标 + 自适应图标 */
const fs = require('fs');
const path = require('path');
const puppeteer = require('../web/node_modules/puppeteer-core');

const CHROME = 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe';
const RES = path.join('F:', 'LightCable', '.build', 'android', 'res');

// 与发送端 HTML 里 .logo 同款渐变，LC 用浅色玻璃质感、字号更大
function pageHtml(size, opts) {
  const radius = opts.rounded ? (size * 11 / 38) : 0;
  const font = Math.round(size * (opts.glyphRatio || 0.46));
  const bg = opts.withBg
    ? `background-image:
         linear-gradient(158deg, rgba(255,255,255,0.42) 0%, rgba(255,255,255,0.10) 34%, rgba(255,255,255,0) 58%),
         linear-gradient(140deg,#38E1A4 0%,#3AA8FF 100%);`
    : 'background:transparent;';
  const text = opts.withText === false ? '' : 'LC';
  return `<!DOCTYPE html><html><head><meta charset="utf-8"><style>
    html,body{margin:0;padding:0;background:transparent;width:${size}px;height:${size}px;overflow:hidden}
    .logo{
      width:${size}px;height:${size}px;border-radius:${radius}px;${bg}
      display:flex;align-items:center;justify-content:center;
      color:rgba(255,255,255,0.96);
      text-shadow:0 0.045em 0.06em rgba(4,38,56,0.38), 0 0.10em 0.24em rgba(4,38,56,0.30);
      font-weight:800;font-size:${font}px;
      font-family:"Segoe UI","PingFang SC","Microsoft YaHei",system-ui,sans-serif;
      letter-spacing:-0.02em;
    }
  </style></head><body><div class="logo">${text}</div></body></html>`;
}

(async () => {
  const browser = await puppeteer.launch({
    executablePath: CHROME,
    headless: true,
    args: ['--force-color-profile=srgb', '--font-render-hinting=none']
  });
  const page = await browser.newPage();

  async function shot(size, file, opts) {
    await page.setViewport({ width: size, height: size, deviceScaleFactor: 1 });
    await page.setContent(pageHtml(size, opts), { waitUntil: 'load' });
    await new Promise(r => setTimeout(r, 60));
    const buf = await page.screenshot({
      omitBackground: !!opts.transparent,
      clip: { x: 0, y: 0, width: size, height: size }
    });
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, buf);
  }

  const densities = [
    ['mipmap-mdpi', 48], ['mipmap-hdpi', 72], ['mipmap-xhdpi', 96],
    ['mipmap-xxhdpi', 144], ['mipmap-xxxhdpi', 192]
  ];

  for (const [dir, size] of densities) {
    // 传统图标：圆角 + LC
    await shot(size, path.join(RES, dir, 'ic_launcher.png'), { rounded: true, withBg: true });
    // 自适应图标：背景只放渐变（低分辨率足够，省体积），前景只放 LC
    await shot(108, path.join(RES, dir, 'ic_launcher_background.png'),
      { rounded: false, withBg: true, withText: false });
    const fg = Math.round(size * 108 / 48);
    await shot(fg, path.join(RES, dir, 'ic_launcher_foreground.png'),
      { rounded: false, transparent: true, withBg: false, glyphRatio: 0.34 });
    console.log('[icon] ' + dir + ' 完成');
  }

  const anydpi = path.join(RES, 'mipmap-anydpi-v26');
  fs.mkdirSync(anydpi, { recursive: true });
  fs.writeFileSync(path.join(anydpi, 'ic_launcher.xml'),
    '<?xml version="1.0" encoding="utf-8"?>\n' +
    '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n' +
    '    <background android:drawable="@mipmap/ic_launcher_background" />\n' +
    '    <foreground android:drawable="@mipmap/ic_launcher_foreground" />\n' +
    '</adaptive-icon>\n', 'utf8');

  await browser.close();
  console.log('[icon] 全部完成');
})();

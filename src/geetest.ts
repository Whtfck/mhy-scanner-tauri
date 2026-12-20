// 极验：在主 WebView 中加载官方 JS 完成验证（与原版 WebView2 方案等价）
declare global {
  interface Window {
    initGeetest: (opts: unknown, cb: (captchaObj: any) => void) => void;
  }
}

let loaded: Promise<void> | null = null;
function loadScript(): Promise<void> {
  if (!loaded) {
    loaded = new Promise((resolve, reject) => {
      const s = document.createElement("script");
      s.src = "https://static.geetest.com/static/js/gt.0.5.2.js";
      s.onload = () => resolve();
      s.onerror = reject;
      document.head.appendChild(s);
    });
  }
  return loaded;
}

export async function runGeetest(gt: string, challenge: string): Promise<any> {
  await loadScript();
  return new Promise((resolve) => {
    window.initGeetest(
      {
        protocol: "https://",
        gt,
        challenge,
        new_captcha: true,
        product: "bind",
        api_server: "api.geetest.com",
      },
      (captchaObj: any) => {
        captchaObj.onReady(() => captchaObj.verify());
        captchaObj.onSuccess(() => resolve(captchaObj.getValidate()));
      },
    );
  });
}

// 库街区使用极验 v4
declare global {
  interface Window {
    initGeetest4: (opts: unknown, cb: (captchaObj: any) => void) => void;
  }
}

let loaded4: Promise<void> | null = null;
export async function runGeetest4(captchaId: string): Promise<any> {
  if (!loaded4) {
    loaded4 = new Promise((resolve, reject) => {
      const s = document.createElement("script");
      s.src = "https://static.geetest.com/v4/gt4.js";
      s.onload = () => resolve();
      s.onerror = reject;
      document.head.appendChild(s);
    });
  }
  await loaded4;
  return new Promise((resolve) => {
    window.initGeetest4(
      { captchaId, product: "bind", clientType: "android" },
      (captchaObj: any) => {
        captchaObj.onReady(() => captchaObj.showCaptcha());
        captchaObj.onSuccess(() => resolve(captchaObj.getValidate()));
      },
    );
  });
}

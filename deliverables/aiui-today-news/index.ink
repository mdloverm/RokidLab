<script def>
{
  "description": "今日资讯卡片（彩色版/手机预览）：实时时间、天气图标+温度、位置；下方新闻列表。单击进详情，主页双击退出、子页双击返回上一层，上下键逐条选择。",
  "schema": {
    "data": {
      "type": "object",
      "properties": {
        "time": { "type": "string" },
        "date": { "type": "string" },
        "city": { "type": "string" },
        "wicon": { "type": "string" },
        "temp": { "type": "string" },
        "wtext": { "type": "string" },
        "news": { "type": "array" },
        "sel": { "type": "number" },
        "mode": { "type": "string" },
        "note": { "type": "string" }
      }
    }
  }
}
</script>

<script setup>
// Lab 宿主约束：方法平铺顶层；工具调用一律回调式；输入只认 Page 级 onKeyDown/onKeyUp + e.code。
// ⚠️ ink wasm 里 Date 被虚拟化（显示错误时刻），真实时间必须走 get_current_time 工具；
//    但 Date.now() 做相对间隔是准的（官方首页也用它做双击/节流时间窗）。
// ⚠️ 彩色版仅手机预览：配色走 §2.4 全彩 token，打包需 theme=yodaos-sprite-full；上眼镜会退化为绿通道亮度。
// ⚠️ 按键标准（对齐官方 pages/index/index.ink）：onKeyDown 只管滑动，onKeyUp 管确认/双击；
//    双击确认键 = 360ms 内第二次 → 主页 wx.exitMiniProgram() 退出、子页返回上一层。
export default {
  data: {
    time: '--:--', date: '', city: '定位中', wicon: '◌', temp: '--°', wtext: '',
    news: [], sel: 0, mode: 'home', showHome: true, showDetail: false, scrollTop: 0, note: ''
  },
  onLoad() {
    this.loadTime();                                  // 真实时间（工具），不用本地时钟
    this._timer = setInterval(() => this.loadTime(), 60000);
    this.loadCity();
    this.loadWeather();       // city 留空 → 工具内部按坐标定位，最可靠
    this.loadNews('今日新闻');
  },
  onUnload() { if (this._timer) clearInterval(this._timer); },
  onMessage(e) {
    var m = (e && e.data) ? e.data : e;
    if (globalThis.Lab && globalThis.Lab.onHostMessage(e)) return;
    if (m && m.type === 'launch') this.onLaunch(m.params || {});
  },
  onLaunch(p) {
    var kw = p.keyword || p.query || '';
    if (kw) { this.setData({ note: '搜索：' + kw, sel: 0, mode: 'home', showHome: true, showDetail: false }); this.loadNews(kw); }
  },
  // 工具回执形如「当前时间：2026年12月7日 星期一 11:01」——解析出时刻与日期
  loadTime() {
    var self = this;
    globalThis.Lab.callTool('get_current_time', {}, function (res, err) {
      if (err) return;
      var text = String(res == null ? '' : res);
      var tm = text.match(/(\d{1,2}:\d{2})/);
      var dm = text.match(/(\d{1,2})月(\d{1,2})日/);
      var wm = text.match(/星期([一二三四五六日])/);
      var patch = {};
      if (tm) patch.time = tm[1];
      if (dm && wm) patch.date = dm[1] + '月' + dm[2] + '日 周' + wm[1];
      else if (dm) patch.date = dm[1] + '月' + dm[2] + '日';
      if (patch.time || patch.date) self.setData(patch);
    });
  },
  // 只用于显示；绝不把路段级地址拿去查天气（geocode 查不到）
  loadCity() {
    var self = this;
    globalThis.Lab.callTool('get_location', {}, function (res, err) {
      if (err) { self.setData({ city: '当前位置' }); return; }
      var text = String(res == null ? '' : res);
      var addr = text.replace(/^[^：:]*[：:]\s*/, '').split('（')[0].split('(')[0].trim();
      var short = addr;
      var m = addr.match(/^(.{2,12}?(?:市|县|区)) /);
      if (m) short = m[1];
      self.setData({ city: short || '当前位置' });
    });
  },
  loadWeather() {
    var self = this;
    // ⚠️ 不传 city：WeatherTools 自动定位 + 经纬度直查，路段地址走按名 geocode 会失败。
    globalThis.Lab.callTool('get_weather', { date: 'today' }, function (res, err) {
      if (err) { self.setData({ temp: '--°', wtext: '天气暂不可用' }); return; }
      var line = String(res == null ? '' : res).split('\n')[0].trim();
      var mTemp = line.match(/(-?\d+(?:\.\d+)?)℃/);
      var mDesc = line.match(/实况：([^，]+)/);
      var desc = mDesc ? mDesc[1].trim() : '';
      self.setData({
        wicon: self.weatherIcon(desc),
        temp: mTemp ? Math.round(parseFloat(mTemp[1])) + '°' : '--°',
        wtext: desc || line.slice(0, 16)
      });
    });
  },
  weatherIcon(desc) {
    if (!desc) return '◌';
    if (/雷/.test(desc)) return '⚡';
    if (/雨/.test(desc)) return '☂';
    if (/雪/.test(desc)) return '❄';
    if (/云|阴/.test(desc)) return '☁';
    if (/晴/.test(desc)) return '☀';
    if (/雾|霾/.test(desc)) return '≋';
    return '◌';
  },
  loadNews(keyword) {
    var self = this;
    globalThis.Lab.callTool('search_web', { query: keyword || '今日新闻' }, function (res, err) {
      if (err) { self.setData({ news: self.fallbackNews('新闻暂不可用：' + err) }); return; }
      var text = String(res == null ? '' : res);
      var items = [];
      var re = /\[(\d+)\]\s*([^\n]+)/g;
      var m;
      while ((m = re.exec(text)) !== null && items.length < 10) {
        var title = m[2].trim();
        var after = text.slice(m.index + m[0].length, m.index + m[0].length + 400);
        var sm = after.match(/摘要：([^\n]+)/);
        items.push({ title: title, summary: sm ? sm[1].trim().slice(0, 120) : '', source: '' });
      }
      self.setData({ news: items.length ? items : self.fallbackNews('暂时没有取到新闻，请稍后重试'), sel: 0 });
    });
  },
  fallbackNews(msg) {
    return [{ title: msg, summary: '', source: '' }];
  },
  retry() {
    if (this.data.mode === 'home') {
      this.setData({ city: '定位中', news: [], note: '' });
      this.loadTime(); this.loadCity(); this.loadWeather(); this.loadNews('今日新闻');
    }
  },
  // 单击进入详情：必须有定义，否则 this.enter() 抛 TypeError（单击没反应）
  enter() {
    var n = this.data.news.length;
    if (!n) { this.setData({ note: '暂无内容可进入' }); return; }
    this.setData({ mode: 'detail', showHome: false, showDetail: true, scrollTop: 0 });
  },
  // 双击返回上一层：详情→列表；列表则不处理（退出交给 exit()）
  back() {
    if (this.data.mode === 'detail') this.setData({ mode: 'home', showHome: true, showDetail: false });
    else if (this.data.note) this.setData({ note: '' });
  },
  // 主页双击 = 退出 AIUI（官方标准：wx.exitMiniProgram → closeRequested → Activity finish）
  exit() {
    if (typeof wx !== 'undefined' && wx.exitMiniProgram) {
      wx.exitMiniProgram({ fail: () => this.setData({ note: '退出未获宿主批准' }) });
    } else {
      this.setData({ note: '当前宿主不支持退出' });
    }
  },
  handleSwipe(k) {
    var n = this.data.news.length;
    if (this.data.mode === 'home') {
      if (k === 'up') this.setData({ sel: (this.data.sel - 1 + Math.max(n, 1)) % Math.max(n, 1) });
      else if (k === 'down') this.setData({ sel: (this.data.sel + 1) % Math.max(n, 1) });
    } else {
      if (k === 'up') this.setData({ scrollTop: Math.max(0, this.data.scrollTop - 100) });
      else if (k === 'down') this.setData({ scrollTop: this.data.scrollTop + 100 });
    }
  },
  noteSwipe() {
    this.lastSwipeAt = Date.now();
    // ⚠️ 镜腿滑动**开头也会发一个 GlobalHook**（固件把「手指接触触摸条」报成它），
    //   然后才跟 Arrow*。实测序列：GlobalHook →(+85~130ms)→ ArrowRight/Down。
    //   若不在这里撤销待执行的单击，「滑一下」会被 360ms 后的 enter() 当成点击进入。
    if (this._singleTimer) { clearTimeout(this._singleTimer); this._singleTimer = null; }
    this.lastClickAt = 0;   // 同时清掉，否则滑完再轻触会被误判成双击
  },
  // 确认键（单击/双击）统一在 onKeyUp 处理——对齐官方 pages/index/index.ink。
  // 手机手势层把单击/双击都发成 Enter，没有独立双击键，靠时间窗区分：
  //   360ms 内第二次 → 双击：主页退出、子页返回上一层
  //   否则 → 单击：延时 360ms 进详情（双击时取消，避免"进了又退回"）
  onConfirm() {
    var now = Date.now();
    if (now - (this.lastClickAt || 0) < 360) {
      this.lastClickAt = 0;
      if (this._singleTimer) { clearTimeout(this._singleTimer); this._singleTimer = null; }
      this._lastDoubleAt = now;   // 双击手势末尾还会跟一个 Backspace，别重复返回
      if (this.data.mode === 'detail') this.back();
      else this.exit();
      return;
    }
    // 紧邻滑动的末端触碰不当确认（官方 SWIPE_CONFIRM_LOCK 的同类保护）
    if (now - (this.lastSwipeAt || 0) < 200) return;
    this.lastClickAt = now;
    var self = this;
    this._singleTimer = setTimeout(function () {
      self._singleTimer = null;
      // 双保险：方向键若晚于 360ms 才到（手指按得慢），这一次也已被 noteSwipe 记下
      if (Date.now() - (self.lastSwipeAt || 0) < 400) return;
      if (self.data.mode === 'home') self.enter();
    }, 360);
  },
  onKeyDown(e) {
    if (e && e.preventDefault) e.preventDefault();
    var k = e && e.code ? e.code : '';
    var map = {
      ArrowUp: 'up', ArrowDown: 'down', ArrowLeft: 'up', ArrowRight: 'down'
    };
    var swipe = map[k];
    if (swipe) {
      this.noteSwipe();
      // 一次镜腿/快滑连发多个同向 keydown → 220ms 内同向只算一次
      var now = Date.now();
      if (this._navAt && now - this._navAt < 220 && this._navDir === swipe) return true;
      this._navAt = now; this._navDir = swipe;
      this.handleSwipe(swipe);
    }
    return true;
  },
  onKeyUp(e) {
    if (e && e.preventDefault) e.preventDefault();
    var k = e && e.code ? e.code : '';
    // 排障留痕（别删）：眼镜上按键有没有送到页面，看 logcat
    // `AiuiLink: js[LOG]: [news] keyup=Backspace mode=detail` 即证。
    console.log('[news] keyup=' + k + ' mode=' + this.data.mode);
    // ⚠️ 眼镜实机按键契约（2026-12-07 抓 AiuiLink 日志逐条核对，别再凭猜测改）：
    //   ① 镜腿轻触        → GlobalHook（kc=83），有时同义发 Enter（kc=66）
    //   ② 触摸条滑动      → ArrowUp/Down/Left/Right
    //   ③ 双击（连续两次）→ GlobalHook ×2，随后**再补一个 Backspace**（kc=4）
    //      ⇒ Backspace 是「返回」的官方信号（events.md：Backspace=Back action），
    //        不是每次操作都附赠的干扰键；老版本无条件吞掉它，双击返回才一直失效。
    //   ④ 「吞掉 Backspace」还有个副作用：宿主 AiuiLinkActivity 有
    //      「1.5s 内两次 BACK → finish()」逃生逻辑，靠的是 kc=4。
    if (k === 'Backspace') {
      // 双击已由 GlobalHook 时间窗处理过 → 这个收尾 Backspace 不再重复返回
      if (Date.now() - (this._lastDoubleAt || 0) < 700) return true;
      this.onBackKey();
      return true;
    }
    if (k === 'GlobalHook' || k === 'Enter' || k === 'KeyZ') this.onConfirm();
    return true;
  },
  // Backspace 语义：详情→回列表；列表根层→请求退出 AIUI
  onBackKey() {
    if (this.data.mode === 'detail') this.back();
    else this.exit();
  },
  // 触摸兜底（手机预览/眼镜若放行触摸）：点击 = 选中并进详情，
  // 不走 onConfirm 的双击时间窗——否则手机上点两下会被判成「双击返回」而进不去。
  onTapItem(e) {
    var i = e && e.currentTarget ? Number(e.currentTarget.dataset.i) : NaN;
    if (!isNaN(i)) this.setData({ sel: i });
    if (this.data.mode === 'home') this.enter();
  }
};
</script>

<page>
<view class="screen">
  <view class="frame">
    <!-- 版头：天气图标+温度 | 时间 | 位置，三块用竖线分隔 -->
    <view class="header">
      <view class="wx-col">
        <text class="wicon">{{ wicon }}</text>
        <view class="wx-txt">
          <text class="temp">{{ temp }}</text>
          <text class="wtext">{{ wtext }}</text>
        </view>
      </view>
      <view class="sep"></view>
      <view class="time-col">
        <text class="time">{{ time }}</text>
        <text class="date">{{ date }}</text>
      </view>
      <view class="sep"></view>
      <view class="city-col">
        <text class="city-label">位置</text>
        <text class="city">{{ city }}</text>
      </view>
    </view>

    <!-- 用 class 三元切换显隐（官方验证过 class 支持 {{cond ? 'x' : ''}}），
         避免条件指令增删节点——后者对运行时反复切换响应不可靠，
         会导致 back() 改了 mode 但视图不刷新（双击第一次看着没反应）。 -->
    <view class="list {{ showDetail ? 'hide' : '' }}">
      <view ink:for="{{ news }}" ink:for-item="it" ink:for-index="i" ink:key="i"
            class="item {{ sel === i ? 'on' : '' }}" data-i="{{ i }}" bindtap="onTapItem">
        <view class="bar"></view>
        <text class="t">{{ it.title }}</text>
      </view>
      <view ink:if="{{ news.length === 0 }}" class="empty">
        <text class="t">正在拉取今日新闻…</text>
      </view>
      <view ink:if="{{ note }}" class="hint"><text>{{ note }}</text></view>
      <view class="hint"><text>上下键选择 · 单击进详情 · 双击返回/退出</text></view>
    </view>

    <view class="detail {{ showHome ? 'hide' : '' }}">
      <text class="dtitle">{{ news.length ? news[sel].title : '' }}</text>
      <scroll-view class="body" scroll-y="true" scroll-top="{{ scrollTop }}">
        <text class="dtext">{{ news.length ? news[sel].summary : '' }}</text>
        <view class="hint"><text>上下键滚动正文 · 双击返回上一层</text></view>
      </scroll-view>
    </view>
  </view>
</view>
</page>

<style>
/* 彩色版（§2.4）：page 根仍纯黑不透明；内部卡片用全彩 token。仅手机预览，上眼镜会退化为绿亮度。 */
page { width: 450px; height: 100%; background-color: #000000FF; overflow: hidden; position: relative; }
/* 高度 100% 跟随宿主画布（手机 480x640 / 眼镜 480x400），flex 居中让卡片永远在画布正中 */
.screen { display: flex; align-items: center; justify-content: center; width: 100%; height: 100%; box-sizing: border-box; }
.frame { display: flex; flex-direction: column; box-sizing: border-box; width: 430px; padding: 16px; border: 1px solid #2b3a55; border-radius: 14px; background-color: #1a2233; }
.header { display: flex; flex-direction: row; align-items: center; padding-bottom: 14px; border-bottom: 1px solid #2b3a55; }
.wx-col { display: flex; flex-direction: row; align-items: center; }
.wicon { font-size: 34px; color: #f5a623; margin-right: 8px; line-height: 38px; }
.wx-txt { display: flex; flex-direction: column; }
.temp { font-size: 26px; color: #4da3ff; font-weight: bold; line-height: 28px; }
.wtext { font-size: 11px; color: #9fb0c7; }
.sep { width: 1px; height: 36px; background-color: #2b3a55; margin: 0 12px; }
.time-col { display: flex; flex-direction: column; }
.time { font-size: 32px; color: #e8eef7; font-weight: bold; line-height: 36px; letter-spacing: 1px; }
.date { font-size: 11px; color: #9fb0c7; }
.city-col { display: flex; flex-direction: column; align-items: flex-end; }
.city-label { font-size: 10px; color: #9fb0c7; }
.city { font-size: 15px; color: #34d17b; font-weight: bold; margin-top: 2px; }
.list { margin-top: 12px; }
.item { display: flex; flex-direction: row; align-items: center; padding: 8px; border-radius: 8px; border: 1px solid transparent; }
.item.on { background: #34d17b; border: 1px solid #34d17b; }
.bar { width: 4px; height: 16px; border-radius: 2px; background: #2b3a55; margin-right: 8px; }
.item.on .bar { background: #0d1220; }
.t { font-size: 14px; color: #e8eef7; flex: 1; line-height: 20px; }
.item.on .t { color: #0d1220; }
.empty { padding: 12px 8px; }
.hint { margin-top: 8px; padding: 0 8px; }
.hint text { font-size: 11px; color: #9fb0c7; }
.detail { margin-top: 10px; display: flex; flex-direction: column; }
.dtitle { font-size: 17px; color: #4da3ff; font-weight: bold; padding: 4px 8px; }
.body { height: 220px; }
.dtext { font-size: 13px; color: #e8eef7; line-height: 22px; padding: 4px 8px; }
/* 常驻视图的显隐开关：必须放在 .list/.detail 之后以覆盖其 display */
.hide { display: none; }
</style>

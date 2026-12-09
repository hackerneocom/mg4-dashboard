/* 车机快捷动作库
 *
 * 加新功能：在 REG 里加一项，页面上放个容器再 ACT.bar('key', '#容器')。
 * 执行走 /act 接口（img 发 GET，不受 CORS 限制），不等响应；
 * 结果由每秒一次的 onData 推送体现，页面自己调 ACT.mark() 高亮。
 */
var ACT = (function () {
  'use strict';

  /* 每项字段：
   *   d     display id，0 = 主屏
   *   act   启动时带的 action，能直接落到目标页（冷启动才生效）
   *   a     启动的组件，空串表示不启动、直接在当前页点
   *   nav   找不到目标时的导航路径（按顺序点这些文字）
   *   opt   按钮文字，按钮组按它生成，顺序必须与设置页一致
   *   aidl  可选：AIDL 名。有它就直写，不走无障碍点 UI
   *   tgt   可选：真实点击目标，与 opt 同序；缺省用 opt 的文字。
   *         @ 开头表示设置页的 view-id：有些设置项的文字不在无障碍树里
   *         （被合并进容器），但 id 一定在
   *   label 按钮组前缀文字
   */
  var REG = {
    wiper: {
      d: 0,
      act: 'com.zone.intent.tab.vehiclesettings',
      a: 'com.zone.hmi.settings/.ui.MainFragmentActivity',
      nav: ['雨刮后视镜'],
      opt: ['低', '标准', '高', '极高'],
      tgt: ['@c_tab_indicator_item_text#0', '@c_tab_indicator_item_text#1',
            '@c_tab_indicator_item_text#2', '@c_tab_indicator_item_text#3'],
      label: '雨刮'
    },
    win: {
      d: 0,
      act: 'com.zone.intent.tab.vehiclesettings',
      a: 'com.zone.hmi.settings/.ui.MainFragmentActivity',
      nav: ['门窗'],
      opt: ['锁车自动关窗', '全关', '全开', '通风'],
      tgt: ['@outer_door_lock_wrap_1', '@outer_door_ivi_window_fully_closed',
            '@outer_door_ivi_window_fully_open', '@outer_door_ivi_window_wind'],
      label: '车窗'
    },
    drive: {
      d: 0,
      /* tab.driveexperience 直达「驾驶体验」，不点左侧导航——
         左侧导航是 RecyclerView，滚下去后上方项会被回收出无障碍树 */
      act: 'com.zone.intent.tab.driveexperience',
      a: 'com.zone.hmi.settings/.ui.MainFragmentActivity',
      nav: [],
      opt: ['单踏板控制'],
      /* 驾驶体验页的 RecyclerView 里只有这一个 item，@item#0 就是它。
         没有 outer_* 那种专属 id，文字也搜不到（节点被合并） */
      tgt: ['@item#0'],
      label: '驾驶'
    },
    light: {
      d: 0,
      /* tab.light 直达「灯光 > 外部车灯」，不用点左侧导航。
         左侧导航是 RecyclerView，滚下去后上方项会被回收出无障碍树，
         文字和 id 都查不到（实测点过「安全」之后「灯光」就找不到了）。 */
      act: 'com.zone.intent.tab.light',
      a: 'com.zone.hmi.settings/.ui.MainFragmentActivity',
      nav: [],
      opt: ['关闭', '示宽', '近光', '自动'],
      /* 示宽灯/近光灯是纯图标没有文字，只能用 c_tab_indicator_item_image 的索引；
         该页正好只有这两个 image，size=2 */
      tgt: ['@c_tab_indicator_item_text#0', '@c_tab_indicator_item_image#0',
            '@c_tab_indicator_item_image#1', '@c_tab_indicator_item_text#1'],
      /* 按钮顺序和 MASTER_LIGHT_MODE 的值不是一回事：
         关闭=0 自动=1 示宽灯=2 近光灯=3，高亮时要按这张表换算 */
      val: [0, 2, 3, 1],
      label: '车灯'
    },
    /* 键名用 wirelesscharging 不用 charge：车本身还有充电相关功能，charge 会撞语义 */
    /* 只有 aidl 一项：fire() 见到 aidl 就直接写，不再进设置页点 UI，
       所以不需要 act / a / nav / tgt（那些是无障碍那条路的参数） */
    wirelesscharging: {
      opt: ['无线充电'],
      aidl: 'wirelesscharging',
      label: '无线充电'
    }
  };

  /* 开关类按钮的当前状态，页面每帧通过 setState() 更新；
     AIDL 直写时要按它取反（开关只有开/关，没有"目标值"这一说） */
  var state = {};

  function setState(key, on) {
    state[key] = !!on;
  }

  /** 发起一次动作。key 是 REG 里的名字，idx 是 opt 下标。 */
  function fire(key, idx) {
    var c0 = REG[key];
    if (c0 && c0.aidl) {
      var on = state[key] ? 0 : 1;
      var im0 = new Image();
      im0.src = 'http://127.0.0.1:8090/aidlset?k=' + c0.aidl + '&v=' + on;
      return;
    }
    var c = REG[key];
    if (!c || idx < 0 || idx >= c.opt.length) return;
    var t = (c.tgt && c.tgt[idx]) || c.opt[idx];
    var img = new Image();
    /* 页面是 file:// 加载的，这里必须写完整地址：
       '/act' 会被解析成 file:///act，根本发不到 8090 */
    img.src = 'http://127.0.0.1:8090/act?d=' + c.d
      + '&x=' + encodeURIComponent(c.act || '')
      + '&a=' + encodeURIComponent(c.a || '')
      + '&t=' + encodeURIComponent(t)
      + '&nav=' + c.nav.map(encodeURIComponent).join(',')
      + '&_=' + Date.now();
  }

  /** 把按钮组渲染到容器里。容器的样式由页面 CSS 决定。 */
  function bar(key, sel) {
    var c = REG[key], box = document.querySelector(sel);
    if (!c || !box) return;
    var h = '<span>' + (c.label || key) + '</span>';
    for (var i = 0; i < c.opt.length; i++) {
      h += '<button data-k="' + key + '" data-i="' + i + '">' + c.opt[i] + '</button>';
    }
    box.innerHTML = h;
    box.addEventListener('click', function (e) {
      var t = e.target;
      if (t.tagName !== 'BUTTON') return;
      fire(t.getAttribute('data-k'), parseInt(t.getAttribute('data-i'), 10));
      e.preventDefault();
    }, { passive: false });
  }

  /** 高亮当前值。v 是信号值，直接就是 opt 下标。 */
  function mark(key, v, sel) {
    var c = REG[key], box = document.querySelector(sel);
    if (!box) return;
    var n = (v === null || v === undefined) ? -1 : Number(v);
    /* 有 val 表时把信号值换算成按钮下标（信号值顺序不一定等于按钮顺序） */
    if (c && c.val) n = c.val.indexOf(n);
    var bs = box.querySelectorAll('button');
    for (var i = 0; i < bs.length; i++) {
      bs[i].className = (i === n) ? 'on' : '';
    }
  }

  /** 单独设置某个按钮的选中态，不动同组其他按钮。
   *  用于开关类按钮（只有开/关），区别于 mark() 的多选一。 */
  function one(key, idx, v, sel) {
    var box = document.querySelector(sel);
    if (!box) return;
    var b = box.querySelector('button[data-k="' + key + '"][data-i="' + idx + '"]');
    if (b) b.className = v ? 'on' : '';
  }

  return { fire: fire, bar: bar, mark: mark, one: one, setState: setState, reg: REG };
})();

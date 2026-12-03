Vue.component("footBar", {
  template: `
    <div class="foot">
    <div class="foot-box" :class="{active: activeBtn === 1}" @click="toPage(1)">
      <div class="foot-view"><i class="el-icon-s-home"></i></div>
      <div class="foot-text">首页</div>
    </div>
    <div class="foot-box" :class="{active: activeBtn === 2}" @click="toPage(2)">
      <div class="foot-view"><i class="el-icon-map-location"></i></div>
      <div class="foot-text">地图</div>
    </div>
    <div class="foot-box" @click="toPage(0)">
      <img class="add-btn" src="/imgs/add.png" alt="">
    </div>
    <div class="foot-box" :class="{active: activeBtn === 3}" @click="toPage(3)">
      <div class="foot-view">
        <i class="el-icon-chat-dot-round"></i>
        <span class="foot-dot" v-if="unreadCount > 0"></span>
      </div>
      <div class="foot-text">消息</div>
    </div>
    <div class="foot-box" :class="{active: activeBtn === 4}" @click="toPage(4)">
      <div class="foot-view"><i class="el-icon-user"></i></div>
      <div class="foot-text">我的</div>
    </div>
  </div>
  `,
  data() {
    return {
      unreadCount: 0 // 未读评论数，>0 时消息 tab 显示红点
    }
  },
  props: ['activeBtn'],
  created() {
    this.queryUnreadCount();
    // 消息页标记已读后派发该事件，红点立即消失
    window.addEventListener("messages-read", this.clearUnread);
  },
  beforeDestroy() {
    window.removeEventListener("messages-read", this.clearUnread);
  },
  methods: {
    queryUnreadCount() {
      // 未登录（首页可游客浏览）不查，避免 401 跳登录
      if (!sessionStorage.getItem("token")) return;
      axios.get("/blog-comments/unread-count")
        .then(({data}) => this.unreadCount = data || 0)
        // 红点属于辅助提示，请求失败静默忽略，不打扰用户
        .catch(() => {})
    },
    clearUnread() {
      this.unreadCount = 0;
    },
    toPage(i) {
      if (i === 0) {
        location.href = "/blog-edit.html"
      } else if (i === 4) {
        location.href = "/info.html"
      } else if (i === 1){
        location.href = "/"
      } else if (i === 3){
        location.href = "/message.html"
      }
    }
  }
})
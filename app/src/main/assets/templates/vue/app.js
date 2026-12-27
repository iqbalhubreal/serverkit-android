// Edit this file and save: the page reloads by itself.
Vue.createApp({
  data() {
    return { version: Vue.version, text: '', items: ['Try editing app.js'] };
  },
  methods: {
    add() {
      if (!this.text.trim()) return;
      this.items.push(this.text.trim());
      this.text = '';
    }
  }
}).mount('#app');

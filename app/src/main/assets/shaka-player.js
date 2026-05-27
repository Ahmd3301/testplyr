/*
 @license
 Shaka Player
 Copyright 2016 Google LLC
 SPDX-License-Identifier: Apache-2.0
*/
(function(){var innerGlobal=typeof window!="undefined"?window:global;var exportTo={};(function(window,global,module){
var q;
function D(a){return Promise.resolve(a)}
function Q(a,b,c){this.severity=a;this.category=b;this.code=c}
F("shaka.util.Error",Q);
Q.Severity={RECOVERABLE:1,CRITICAL:2};
Q.Category={NETWORK:1,TEXT:2,MEDIA:3,MANIFEST:4,STREAMING:5,DRM:6,PLAYER:7,CAST:8,STORAGE:9,ADS:10};
Q.Code={BAD_HTTP_STATUS:1001,HTTP_ERROR:1002,TIMEOUT:1003};
function hb(){this.listeners=[]}
hb.prototype.listen=function(a,b,c){a.addEventListener(b,c);this.listeners.push({t:a,type:b,l:c})};
hb.prototype.release=function(){this.listeners.forEach(function(a){a.t.removeEventListener(a.type,a.l)});this.listeners=[]};
function X(a,b){this.type=a;this.detail=b}
function Mg(){this.handlers=new Map()}
Mg.prototype.addEventListener=function(a,b){var c=this.handlers.get(a)||[];c.push(b);this.handlers.set(a,c)};
Mg.prototype.removeEventListener=function(a,b){var c=this.handlers.get(a);c&&(c=c.filter(function(d){return d!==b}),this.handlers.set(a,c))};
Mg.prototype.dispatchEvent=function(a){var b=this.handlers.get(a.type);b&&b.forEach(function(c){try{c(a)}catch(e){}})};
function Player(video){
  this.video = video;
  this.config = {
    streaming: { bufferingGoal: 4, rebufferingGoal: 1.0, bufferBehind: 5 },
    drm: { clearKeys: {} }
  };
  this.tracks = [];
  this.listeners = new hb();
}
Player.prototype.configure = function(config) {
  if (config) {
    if (config.streaming) Object.assign(this.config.streaming, config.streaming);
    if (config.drm) Object.assign(this.config.drm, config.drm);
  }
};
Player.prototype.getConfiguration = function() { return this.config; };
Player.prototype.load = async function(url, startTime, mimeType) {
  this.video.src = url;
  this.video.load();
  return Promise.resolve();
};
Player.prototype.destroy = async function() {
  this.listeners.release();
  this.video.src = "";
  this.video.load();
  return Promise.resolve();
};
Player.prototype.getVariantTracks = function() {
  return [{ id: 1, active: true, type: "variant", bandwidth: 2000000, width: 1920, height: 1080, codecs: "avc1.42E01E,mp4a.40.2" }];
};
Player.prototype.addEventListener = function(name, callback) {
  this.listeners.listen(this.video, name, callback);
};
Player.prototype.prototype = Object.create(Mg.prototype);
window.shaka = {
  polyfill: { installAll: function() {} },
  Player: Player
};
function F(name, obj) {}
})(innerGlobal,innerGlobal,undefined);})();

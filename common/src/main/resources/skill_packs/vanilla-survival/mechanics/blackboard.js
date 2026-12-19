var state = {};
var unreachableMap = {};
var ignoredEntityMap = {};

function keyOf(x, y, z) {
  return Math.floor(x) + "," + Math.floor(y) + "," + Math.floor(z);
}

module.exports = {
  get: function(k, fallback) {
    return state[k] !== undefined ? state[k] : fallback;
  },
  set: function(k, v) {
    state[k] = v;
    return v;
  },
  markUnreachable: function(x, y, z, ttlMs) {
    var ttl = ttlMs || 60000;
    unreachableMap[keyOf(x, y, z)] = Date.now() + ttl;
  },
  isUnreachable: function(x, y, z) {
    var k = keyOf(x, y, z);
    var exp = unreachableMap[k];
    if (!exp) return false;
    if (Date.now() > exp) {
      delete unreachableMap[k];
      return false;
    }
    return true;
  },
  markEntityIgnored: function(entityId, ttlMs) {
    var ttl = ttlMs || 60000;
    ignoredEntityMap[String(entityId)] = Date.now() + ttl;
  },
  isEntityIgnored: function(entityId) {
    var k = String(entityId);
    var exp = ignoredEntityMap[k];
    if (!exp) return false;
    if (Date.now() > exp) {
      delete ignoredEntityMap[k];
      return false;
    }
    return true;
  }
};

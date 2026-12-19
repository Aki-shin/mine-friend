var stableActivity = "";
var candidateActivity = "";
var candidateStreak = 0;

function classifyActivity(tel) {
  if (!tel || tel.secondsTracked < 3.0) return "observing";
  if (tel.hurtEvents15s >= 2 || (tel.handSwings15s >= 8 && tel.blocksBroken15s === 0 && (tel.mainHandId.indexOf("sword") !== -1 || tel.mainHandId.indexOf("bow") !== -1))) {
    return "fighting";
  }
  if (tel.usingContainer) return "using_container";
  if (tel.blocksPlaced15s >= 3) return "building";
  if (tel.blocksBroken15s >= 3) return "mining_or_chopping";
  if (tel.distanceMoved15s >= 22.0) return "traveling";
  return "idle";
}

function isHighSignalActivity(act) {
  return act === "fighting" || act === "building" || act === "mining_or_chopping" || act === "using_container";
}

module.exports = {
  tick: function(ctx) {
    if (!ctx.friend.present) return;
    var tel = ctx.friend.getRecentTelemetry();
    if (!tel) return;

    var detected = classifyActivity(tel);
    if (detected === "observing") return;

    if (detected === candidateActivity) {
      candidateStreak++;
    } else {
      candidateActivity = detected;
      candidateStreak = 1;
    }

    if (candidateStreak >= 2 && detected !== stableActivity) {
      var prev = stableActivity;
      stableActivity = detected;
      var summary = ctx.friend.name + " activity: " + detected + " (hand=" + tel.mainHandId + ", broken15s=" + tel.blocksBroken15s + ", placed15s=" + tel.blocksPlaced15s + ")";
      ctx.state.setFriendState({
        inferredActivity: detected,
        summary: summary,
        hand: tel.mainHandId,
        lastChangedBlock: tel.lastChangedBlockId
      });

      // Only wake the LLM for meaningful collaborative transitions (suppress idle/traveling spam)
      if (prev && isHighSignalActivity(detected)) {
        ctx.state.pushStm("social", summary);
        ctx.events.publishCognitive("friend_activity_changed", detected, summary, {
          friend: ctx.friend.name,
          previous: prev,
          activity: detected,
          mainHand: tel.mainHandId,
          lastBlock: tel.lastChangedBlockId
        }, 45);
      }
    }
  }
};

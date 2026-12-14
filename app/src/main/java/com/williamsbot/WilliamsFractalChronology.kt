package com.williamsbot

/** Source proof only. Never infer the pivot from confirmation minus two bars. */
internal fun provenTc2ReanchorPivot(fractal:Boolean, signalAt:Long, centerAt:Long?):Long? {
    if(signalAt<=0L) return null
    if(!fractal) return signalAt
    val center=centerAt ?: return null
    if(center<=0L || center>=signalAt) return null
    val delta=signalAt-center
    val hour=3_600_000L
    return center.takeIf { delta>=2*hour && delta%hour==0L }
}

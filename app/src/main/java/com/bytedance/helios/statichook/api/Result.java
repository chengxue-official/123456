package com.bytedance.helios.statichook.api;

@SuppressWarnings({"unused", "WeakerAccess"})
public class Result {
    private boolean isIntercept;
    private Object returnValue;

    public Result() { this(false, null); }

    public Result(boolean isIntercept, Object returnValue) {
        this.isIntercept = isIntercept;
        this.returnValue = returnValue;
    }

    public boolean isIntercept() { return isIntercept; }
    public Object getReturnValue() { return returnValue; }
    public void setIntercept(boolean intercept) { this.isIntercept = intercept; }
    public void setReturnValue(Object returnValue) { this.returnValue = returnValue; }
}

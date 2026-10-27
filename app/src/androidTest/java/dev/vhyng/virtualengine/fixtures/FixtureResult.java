package dev.vhyng.virtualengine.fixtures;

import android.os.Parcel;
import android.os.Parcelable;

public final class FixtureResult implements Parcelable {
    public final String value;
    public FixtureResult(String value) { this.value = value; }
    @Override public int describeContents() { return 0; }
    @Override public void writeToParcel(Parcel destination, int flags) { destination.writeString(value); }
    public static final Creator<FixtureResult> CREATOR = new Creator<FixtureResult>() {
        @Override public FixtureResult createFromParcel(Parcel source) { return new FixtureResult(source.readString()); }
        @Override public FixtureResult[] newArray(int size) { return new FixtureResult[size]; }
    };
}

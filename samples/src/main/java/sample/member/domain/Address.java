package sample.member.domain;

/** Member の中に入れる住所。mapper XML では #{address.city} のように入れ子のプロパティとして読む */
public class Address {

    private String city;
    private String zip;

    public Address() {
    }

    public Address(String city, String zip) {
        this.city = city;
        this.zip = zip;
    }

    public String getCity() {
        return city;
    }

    public void setCity(String city) {
        this.city = city;
    }

    public String getZip() {
        return zip;
    }

    public void setZip(String zip) {
        this.zip = zip;
    }
}

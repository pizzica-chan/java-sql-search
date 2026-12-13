package sample.member.domain;

import java.util.List;

/** 検索の条件をまとめた Entity。並べ替えの列（${sortColumn}）も持つ */
public class MemberCondition {

    private String name;
    private List<String> statuses;
    private Address address;
    private String sortColumn = "id";

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public List<String> getStatuses() {
        return statuses;
    }

    public void setStatuses(List<String> statuses) {
        this.statuses = statuses;
    }

    public Address getAddress() {
        return address;
    }

    public void setAddress(Address address) {
        this.address = address;
    }

    public String getSortColumn() {
        return sortColumn;
    }

    public void setSortColumn(String sortColumn) {
        this.sortColumn = sortColumn;
    }
}

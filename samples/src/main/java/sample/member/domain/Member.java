package sample.member.domain;

import java.util.ArrayList;
import java.util.List;

/** mapper に引数として渡す Entity。getter と setter のほかに、builder でも組み立てられる */
public class Member {

    private Long id;
    private String name;
    private String email;
    private String status;
    private Address address;
    private List<String> tags = new ArrayList<>();

    public static Builder builder() {
        return new Builder();
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Address getAddress() {
        return address;
    }

    public void setAddress(Address address) {
        this.address = address;
    }

    public List<String> getTags() {
        return tags;
    }

    public void setTags(List<String> tags) {
        this.tags = tags;
    }

    public static class Builder {
        private final Member m = new Member();

        public Builder name(String name) {
            m.setName(name);
            return this;
        }

        public Builder email(String email) {
            m.setEmail(email);
            return this;
        }

        public Builder status(String status) {
            m.setStatus(status);
            return this;
        }

        public Builder address(Address address) {
            m.setAddress(address);
            return this;
        }

        public Member build() {
            return m;
        }
    }
}
